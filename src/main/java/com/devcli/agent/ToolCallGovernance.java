package com.devcli.agent;

import com.devcli.tool.ToolContract;
import com.devcli.tool.ToolStatus;
import com.devcli.tool.ToolInvocationFingerprint;
import com.devcli.tool.CommandResultMetadata;
import com.devcli.tool.ModifiedResource;
import com.devcli.tool.FileReadPage;
import com.devcli.tool.ToolResultArtifact;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;

/** Task-local repeated-observation detection and actionable tool errors. */
final class ToolCallGovernance {
    private static final int REPETITIONS = 3;
    private static final int MAX_PERIOD = 4;
    private final Deque<String> observations = new ArrayDeque<>();
    private String nextAfterWarning;
    private int warnedPeriod;

    record Loop(int period, String tools, String fingerprint, boolean stop) {
        String evidence() {
            return "工具 " + tools + " 的调用和结果连续重复 " + REPETITIONS + " 个周期"
                    + "（周期 " + period + " 轮，最近结果指纹 " + fingerprint + "）。";
        }
    }

    void reset() {
        observations.clear();
        nextAfterWarning = null;
    }

    Loop observe(List<ToolContract.ToolExecutionResult> results) {
        if (results.isEmpty()) {
            reset();
            return null;
        }
        StringBuilder value = new StringBuilder();
        for (var result : results) {
            value.append(digest(ToolInvocationFingerprint.of(result.name(), result.argumentsJson())))
                    .append(digest(result.status() + "/" + result.errorCode()))
                    .append(digest(result.sideChannels().stream().filter(ToolResultArtifact.class::isInstance)
                            .map(ToolResultArtifact.class::cast).map(ToolResultArtifact::sha256)
                            .filter(hash -> !hash.isBlank()).findFirst().orElse(result.result())));
            for (var channel : result.sideChannels()) {
                if (channel instanceof CommandResultMetadata || channel instanceof FileReadPage
                        || channel instanceof ModifiedResource) value.append(digest(channel.toString()));
            }
            for (var image : result.imageParts()) {
                value.append(digest(image.imageUrl())).append(digest(image.imageBase64()));
            }
        }
        String fingerprint = digest(value.toString());
        if (fingerprint.equals(nextAfterWarning)) return loop(results, fingerprint, warnedPeriod, true);
        nextAfterWarning = null;
        observations.addLast(fingerprint);
        while (observations.size() > REPETITIONS * MAX_PERIOD) observations.removeFirst();
        List<String> recent = new ArrayList<>(observations);
        for (int period = 1; period <= MAX_PERIOD; period++) {
            int start = recent.size() - REPETITIONS * period;
            if (start < 0) continue;
            boolean repeated = true;
            for (int index = start + period; index < recent.size(); index++) {
                if (!recent.get(index).equals(recent.get(index - period))) {
                    repeated = false;
                    break;
                }
            }
            if (repeated) {
                nextAfterWarning = recent.get(recent.size() - period);
                warnedPeriod = period;
                return loop(results, fingerprint, period, false);
            }
        }
        return null;
    }

    private static Loop loop(List<ToolContract.ToolExecutionResult> results, String fingerprint, int period, boolean stop) {
        String tools = results.stream().map(ToolContract.ToolExecutionResult::name).distinct()
                .limit(4).collect(java.util.stream.Collectors.joining("、"));
        return new Loop(period, tools, fingerprint.substring(0, 12), stop);
    }


    static String modelResult(ToolContract.ToolExecutionResult result) {
        if (result.status() == ToolStatus.SUCCESS) return result.result();
        String action = switch (result.errorCode()) {
            case UNKNOWN_TOOL -> "Call search_tools to discover an available tool; do not repeat the unknown name.";
            case INVALID_ARGUMENTS, SEMANTIC_VALIDATION_FAILED ->
                    "Correct the arguments using the schema and authoritative evidence; do not repeat unchanged arguments.";
            case CAPABILITY_DENIED, SKILL_PERMISSION_DENIED, HITL_REJECTED, POLICY_DENIED ->
                    "Do not retry this denied operation or use another tool to bypass it. Choose an allowed action or request human intervention.";
            case STALE_CONTEXT, STALE_TOOL_SNAPSHOT ->
                    "Refresh the affected context or tool definitions before regenerating the call.";
            case TERMINATION_UNCONFIRMED ->
                    "Verify that the earlier tool has stopped and inspect its effects before running further tools.";
            case TIMEOUT, MCP_ERROR, EXECUTION_FAILED ->
                    result.retryable()
                            ? "A bounded retry may be considered after checking execution state; never blindly replay a side effect."
                            : "Do not automatically retry; resolve the reported failure first.";
            default -> "Resolve the reported state before choosing the next action.";
        };
        return result.result() + "\n[tool_feedback status=" + result.status()
                + " code=" + result.errorCode() + " retryable=" + result.retryable() + "]\n" + action;
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
