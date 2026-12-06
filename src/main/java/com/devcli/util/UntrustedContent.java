package com.devcli.util;

import java.util.UUID;

/**
 * 工具正文按原文放入带随机边界的标签，不做转义，避免代码、路径和正则在模型视图中失真。
 * 边界在进程内固定：每次请求都会重新渲染全部历史，逐次变化会破坏 prompt cache；
 * 外部内容生成时无法得知边界，因此不能伪造闭合标签或外层字段。
 */
public final class UntrustedContent {
    public static final String UNTRUSTED = "UNTRUSTED";
    static final String BOUNDARY = UUID.randomUUID().toString().replace("-", "").substring(0, 16);

    private UntrustedContent() { }

    public static String toolResult(String sourceTool, String callId, String content) {
        return "<tool_result source=\"" + attribute(sourceTool) + "\" id=\"" + attribute(callId)
                + "\" trust=\"" + UNTRUSTED + "\" boundary=\"" + BOUNDARY + "\">\n"
                + (content == null ? "" : content)
                + "\n</tool_result boundary=\"" + BOUNDARY + "\">";
    }

    private static String attribute(String value) {
        return value == null || value.isBlank() ? "unknown" : value.replaceAll("[^A-Za-z0-9_.:-]", "_");
    }
}
