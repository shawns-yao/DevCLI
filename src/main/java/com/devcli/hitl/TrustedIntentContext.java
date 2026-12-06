package com.devcli.hitl;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** 当前任务的用户原文。模型消息窗口与压缩投影不参与授权。 */
public final class TrustedIntentContext {
    static final String OPEN_TAG = "<intent_context>";
    static final String CLOSE_TAG = "</intent_context>";

    private static final int MAX_TOTAL_CHARS = 12_000;
    private static final String USER_PREFIX = "User: ";
    private static final String MISSING = "当前任务的用户原文无法完整恢复，请确认本次操作";
    private static final String OVER_BUDGET = "当前任务的可信用户意图超过审批的 " + MAX_TOTAL_CHARS
            + " 字符预算，请确认本次操作";
    private final StringBuilder entries = new StringBuilder();
    private String unavailable;

    public synchronized void begin(String input) {
        if (!isContinuation(input)) {
            reset();
        } else if (entries.isEmpty() && unavailable == null) {
            unavailable = MISSING;
        }
        append(input);
    }

    public synchronized void append(String original) {
        if (unavailable != null || original == null || original.isBlank()) return;
        String input = original.strip();
        int remaining = MAX_TOTAL_CHARS - entries.length() - USER_PREFIX.length() - 1;
        if (input.length() > remaining) {
            unavailable = OVER_BUDGET;
            return;
        }
        String escaped = neutralize(input);
        if (escaped.length() > remaining) {
            unavailable = OVER_BUDGET;
            return;
        }
        entries.append(USER_PREFIX).append(escaped).append('\n');
    }

    public synchronized void restore(List<String> originals, boolean incomplete) {
        reset();
        if (incomplete) unavailable = MISSING;
        else originals.forEach(this::append);
    }

    public synchronized void reset() {
        entries.setLength(0);
        unavailable = null;
    }

    public synchronized String render() {
        if (unavailable != null) throw new IncompleteContextException(unavailable);
        return entries.isEmpty() ? empty() : OPEN_TAG + "\n" + entries + CLOSE_TAG;
    }

    static String empty() {
        return OPEN_TAG + "\n（当前任务尚无可信用户意图）\n" + CLOSE_TAG;
    }

    public static boolean isContinuation(String input) {
        if (input == null) return false;
        String text = input.strip();
        return "继续".equals(text) || "继续上次".equals(text) || "continue".equalsIgnoreCase(text);
    }

    public static String projectScope(Path projectRoot) {
        try {
            byte[] path = projectRoot.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(path));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }

    /** 不允许将缺失约束的投影当作完整授权上下文。 */
    public static final class IncompleteContextException extends IllegalStateException {
        public IncompleteContextException() {
            this(MISSING);
        }

        private IncompleteContextException(String message) {
            super(message);
        }
    }

    static String neutralize(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String escaped = text
                .replace(OPEN_TAG, "\\" + OPEN_TAG)
                .replace(CLOSE_TAG, "\\" + CLOSE_TAG);
        return escaped.replaceAll("(?m)^([ \\t]*)(User|ToolCall):", "$1$2\\\\:");
    }
}
