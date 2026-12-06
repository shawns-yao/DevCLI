package com.devcli.agent;

import com.devcli.event.RunEvent;
import com.devcli.event.RunEventSink;
import com.devcli.llm.LlmClient;
import com.devcli.tool.CommandResultMetadata;
import com.devcli.tool.ToolContract.ToolEffect;
import com.devcli.tool.ToolContract.ToolExecutionResult;
import com.devcli.tool.ToolContract.ToolSnapshot;
import com.devcli.tool.ToolErrorCode;
import com.devcli.workspace.WorkspaceVerificationSnapshot;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 以用户声明的检查、执行器结果与同一文件状态判断本轮交付。 */
final class ReActDeliveryEvidence {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern DECLARATION = Pattern.compile("^验收命令[：:]\\h*(\\S.*)$");
    private static final Pattern TEST_PATH = Pattern.compile(
            "/(?:test|tests|__tests__|spec|specs)/|(?:test\\.java|\\.test\\.[^/]+|\\.spec\\.[^/]+|_test\\.go)$");
    private static final Set<String> QUALITY_FILES = Set.of(
            "pom.xml", "mvnw", "mvnw.cmd", "build.gradle", "build.gradle.kts", "settings.gradle",
            "settings.gradle.kts", "gradle.properties", "gradlew", "gradlew.bat", "makefile",
            "package.json", "pyproject.toml", "pytest.ini", "tox.ini", ".gitlab-ci.yml",
            "jenkinsfile", ".gitignore", "check-source-size.py", "trivy.yaml");

    private final Path projectRoot;
    private final List<String> requiredCommands;
    private final Set<String> modifiedResources = new LinkedHashSet<>();
    private final Map<String, CommandEvidence> checks = new LinkedHashMap<>();
    private boolean auditStarted;
    private WorkspaceVerificationSnapshot initialState;
    private WorkspaceVerificationSnapshot checkStart;
    private WorkspaceVerificationSnapshot checkedState;
    private CommandEvidence latestCommand;
    private String completionReport = "";

    ReActDeliveryEvidence(Path projectRoot, String userInput) {
        this.projectRoot = projectRoot;
        this.requiredCommands = declaredCommands(userInput);
    }

    /** 验收命令在用户原文末尾逐行声明。只采集证据，命令仍经常规工具管线。 */
    private static List<String> declaredCommands(String input) {
        if (input == null || input.isBlank()) return List.of();
        List<String> lines = input.stripTrailing().lines().toList();
        List<String> commands = new ArrayList<>();
        for (int i = lines.size() - 1; i >= 0; i--) {
            var declaration = DECLARATION.matcher(lines.get(i));
            if (!declaration.matches()) break;
            commands.add(declaration.group(1).strip());
        }
        Collections.reverse(commands);
        return commands.stream().distinct().toList();
    }

    void beforeBatch(List<LlmClient.ToolCall> calls, ToolSnapshot tools) {
        boolean checksRequested = !requiredCommands.isEmpty() && calls.stream().anyMatch(call ->
                requestedCheck(call.function().name(), call.function().arguments()) != null);
        checkStart = null;
        if (!auditStarted && (checksRequested || calls.stream().anyMatch(call ->
                changesWorkspace(tools == null ? null : tools.effect(call.function().name()))))) {
            auditStarted = true;
            initialState = capture();
            if (checksRequested) checkStart = initialState;
        } else if (checksRequested) {
            checkStart = capture();
        }
    }

    private static boolean changesWorkspace(ToolEffect effect) {
        return effect == ToolEffect.PROJECT_MUTATION || effect == ToolEffect.HOST_PROCESS
                || effect == ToolEffect.EXTERNAL_MUTATION;
    }

    void observe(List<ToolExecutionResult> results) {
        boolean changed = results.stream().anyMatch(result -> !result.modifiedResources().isEmpty());
        if (changed) {
            results.forEach(result -> modifiedResources.addAll(result.modifiedResources()));
            checks.clear();
            checkedState = null;
            latestCommand = null;
            // 工具批次内的配对顺序无法证明检查晚于修改。
            return;
        }
        Map<String, CommandEvidence> attemptedChecks = new LinkedHashMap<>();
        for (var result : results) {
            for (var channel : result.sideChannels()) {
                if (channel instanceof CommandResultMetadata command) {
                    latestCommand = new CommandEvidence(result.id(), command.exitCode(),
                            result.errorCode() == ToolErrorCode.NONE && !command.cancelled() && !command.timedOut(),
                            command.outputIncomplete());
                    String check = requestedCheck(result.name(), result.argumentsJson());
                    if (check != null) attemptedChecks.put(check, latestCommand);
                }
            }
        }
        if (checkStart == null || attemptedChecks.isEmpty()) return;
        WorkspaceVerificationSnapshot after = capture();
        if (!checkStart.matches(after)) {
            checks.clear();
            checkedState = null;
            return;
        }
        if (!checkStart.matches(checkedState)) checks.clear();
        checkedState = after;
        checks.putAll(attemptedChecks);
    }

    private String requestedCheck(String name, String arguments) {
        if (requiredCommands.isEmpty() || !"execute_command".equals(name) || arguments == null) return null;
        try {
            var args = JSON.readTree(arguments);
            // 声明命令针对项目根。相同命令在子目录执行可能验证另一个模块。
            if (args == null || !".".equals(args.path("cwd").asText("."))) return null;
            String command = args.path("command").asText("").strip();
            return requiredCommands.contains(command) ? command : null;
        } catch (JsonProcessingException invalidArguments) {
            return null;
        }
    }

    String complete(RunEventSink events) {
        WorkspaceVerificationSnapshot current = auditStarted ? capture() : null;
        Set<String> changed = initialState == null || current == null
                ? modifiedResources : initialState.changedPaths(current);
        if (changed.isEmpty() && requiredCommands.isEmpty()) return "";
        List<String> reviewPaths = changed.stream().filter(ReActDeliveryEvidence::requiresReview).sorted().toList();
        Map<String, CommandEvidence> currentChecks = checkedState != null && checkedState.matches(current)
                ? checks : Map.of();
        int passed = (int) currentChecks.values().stream().filter(CommandEvidence::passed).count();
        String reason;
        Status status;
        if (currentChecks.values().stream().anyMatch(CommandEvidence::failed)) {
            status = Status.FAILED;
            reason = "当前文件版本的验收命令执行失败。";
        } else if (requiredCommands.isEmpty()) {
            status = Status.UNVERIFIED;
            reason = "用户未声明验收命令。";
        } else if (passed < requiredCommands.size()) {
            status = Status.UNVERIFIED;
            reason = "当前文件版本仍有验收命令缺少通过记录。";
        } else if (initialState == null || !reviewPaths.isEmpty()) {
            status = Status.UNVERIFIED;
            reason = initialState == null ? "无法取得改动前的文件状态，验收需要复核。"
                    : "声明检查已通过，测试或质量门禁变更需要复核。";
        } else {
            status = Status.VERIFIED;
            reason = "声明检查均已在当前文件版本通过。";
        }
        if (current == null || checkedState == null || !checkedState.matches(current)) {
            if (!requiredCommands.isEmpty()) latestCommand = null;
        }
        completionReport = publish(events, status, changed.size(), passed, reason, reviewPaths, currentChecks);
        return !requiredCommands.isEmpty() && status != Status.VERIFIED ? reason : "";
    }

    String completionReport() {
        return completionReport;
    }

    String appendTo(String response) {
        return append(response, completionReport);
    }

    String interrupted(String response, RunEventSink events) {
        if (modifiedResources.isEmpty() && requiredCommands.isEmpty()) return response;
        List<String> reviewPaths = modifiedResources.stream()
                .filter(ReActDeliveryEvidence::requiresReview).sorted().toList();
        return append(response, publish(events, Status.UNVERIFIED, modifiedResources.size(), 0,
                "本轮执行中止，验收待核验。", reviewPaths, Map.of()));
    }

    String stopped(String reason, RunEventSink events, com.devcli.event.ConversationJournal conversation) {
        WorkspaceVerificationSnapshot current = auditStarted ? capture() : null;
        Set<String> changed = initialState == null || current == null
                ? modifiedResources : initialState.changedPaths(current);
        Map<String, CommandEvidence> usableChecks = checkedState != null && checkedState.matches(current)
                ? checks : Map.of();
        int passed = (int) usableChecks.values().stream().filter(CommandEvidence::passed).count();
        List<String> reviewPaths = changed.stream().filter(ReActDeliveryEvidence::requiresReview).sorted().toList();
        latestCommand = null;
        String changes = changed.isEmpty() ? "已改文件 0 项。"
                : "已改文件 " + String.join("、", changed.stream().sorted().limit(10).toList())
                        + (changed.size() > 10 ? " 等 " + changed.size() + " 项。" : "。");
        String checksState = "当前文件版本有 " + usableChecks.size() + " 项已执行的验收检查。";
        String report = reason + "\n" + publish(events, Status.UNVERIFIED, changed.size(), passed,
                changes + checksState, reviewPaths, usableChecks);
        conversation.add(LlmClient.Message.internalUser(report));
        return report;
    }

    private WorkspaceVerificationSnapshot capture() {
        try {
            return WorkspaceVerificationSnapshot.capture(projectRoot);
        } catch (IOException unavailable) {
            return null;
        }
    }

    private String publish(RunEventSink events, Status status, int modifiedCount, int passed,
                           String reason, List<String> reviewPaths, Map<String, CommandEvidence> currentChecks) {
        String text = "交付验收｜" + status.label + "。文件变更 " + modifiedCount + " 项。";
        var attributes = new LinkedHashMap<String, String>();
        attributes.put("status", status.name().toLowerCase(Locale.ROOT));
        attributes.put("modified_count", Integer.toString(modifiedCount));
        attributes.put("required_checks", Integer.toString(requiredCommands.size()));
        attributes.put("passed_checks", Integer.toString(passed));
        if (!requiredCommands.isEmpty()) {
            text += "声明检查通过 " + passed + "/" + requiredCommands.size() + " 项。";
            attributes.put("check_call_ids", currentChecks.values().stream()
                    .map(CommandEvidence::callId).collect(java.util.stream.Collectors.joining(",")));
        }
        if (latestCommand != null) {
            text += "最近观察到的命令退出码为 " + latestCommand.exitCode() + "。";
            if (latestCommand.outputIncomplete()) text += "输出不完整。";
            attributes.put("command_call_id", latestCommand.callId());
            attributes.put("command_output_incomplete", Boolean.toString(latestCommand.outputIncomplete()));
            attributes.put("command_exit_code", String.valueOf(latestCommand.exitCode()));
        }
        text += " " + reason;
        if (!reviewPaths.isEmpty()) {
            List<String> preview = reviewPaths.stream().limit(10).toList();
            text += "复核路径 " + String.join("、", preview)
                    + (preview.size() < reviewPaths.size() ? " 等 " + reviewPaths.size() + " 项。" : "。");
            attributes.put("review_count", Integer.toString(reviewPaths.size()));
            attributes.put("review_paths", String.join("\n", preview));
        }
        events.emit(new RunEvent.CustomMessage("delivery.evidence", text, attributes));
        return text;
    }

    private static boolean requiresReview(String path) {
        String normalized = "/" + path.replace('\\', '/').toLowerCase(Locale.ROOT);
        String name = normalized.substring(normalized.lastIndexOf('/') + 1);
        return TEST_PATH.matcher(normalized).find() || QUALITY_FILES.contains(name)
                || normalized.contains("/.github/workflows/") || normalized.contains("/.mvn/")
                || normalized.contains("/config/quality/");
    }

    private static String append(String response, String report) {
        if (report.isEmpty()) return response;
        return response.isBlank() ? report : response + "\n\n" + report;
    }

    private enum Status {
        VERIFIED("通过"), FAILED("未通过"), UNVERIFIED("待核验");

        private final String label;

        Status(String label) { this.label = label; }
    }

    private record CommandEvidence(String callId, int exitCode, boolean completed, boolean outputIncomplete) {
        boolean passed() { return completed && !outputIncomplete && exitCode == 0; }
        boolean failed() { return completed && exitCode != 0; }
    }
}
