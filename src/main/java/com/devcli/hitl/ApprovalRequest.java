package com.devcli.hitl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 审批请求 - 描述一次待确认的工具调用
 *
 * 包含工具调用的完整信息，用于向用户展示"即将执行什么操作"。
 */
public record ApprovalRequest(
        String toolName,
        String arguments,
        String dangerLevel,
        String riskDescription,
        String suggestion,
        String callerContext,
        String sensitiveNotice,
        boolean contentReview,
        boolean redactionAllowed,
        boolean hostExecution,
        String commandAllowRule,
        boolean definitionReview,
        boolean taskCommandApprovalAllowed
) {
    public ApprovalRequest(String toolName, String arguments, String dangerLevel,
                           String riskDescription, String suggestion, String callerContext,
                           String sensitiveNotice) {
        this(toolName, arguments, dangerLevel, riskDescription, suggestion, callerContext,
                sensitiveNotice, false, false, false, null, false, false);
    }

    public ApprovalRequest(String toolName, String arguments, String dangerLevel,
                           String riskDescription, String suggestion, String callerContext,
                           String sensitiveNotice, boolean contentReview, boolean redactionAllowed) {
        this(toolName, arguments, dangerLevel, riskDescription, suggestion, callerContext,
                sensitiveNotice, contentReview, redactionAllowed, false, null, false, false);
    }

    public boolean singleDecisionOnly() {
        return contentReview || hostExecution || definitionReview || "save_memory".equals(toolName)
                || "delete_files".equals(toolName) || "revert_turn".equals(toolName);
    }

    public String singleDecisionOptions() {
        if (hostExecution) return hostConfirmationOptions();
        return "请选择：[y] " + (contentReview ? "单次允许原文" : "允许本次")
                + (redactionAllowed ? "  [r] 脱敏后继续" : "")
                + "  [n/Enter] 拒绝";
    }

    public static ApprovalRequest mcpDefinition(String toolName, String arguments, String approvalId,
                                                 String definition) {
        return new ApprovalRequest(toolName, arguments, "MCP 定义变化", "第三方工具定义已变化，原批准失效",
                null, approvalId, definition, false, false, false, null, true, false);
    }

    public String hostConfirmationOptions() {
        if ("project_trust".equals(toolName)) return "请选择：[y] 信任此项目  [n/Enter] 不信任";
        return "请选择：[y] 允许本次"
                + (taskCommandApprovalAllowed ? "  [a] 本任务允许相同命令和目录" : "")
                + (commandAllowRule == null ? "" : "  [p] 总是允许此命令前缀")
                + "  [n/Enter] 拒绝";
    }

    public ApprovalRequest {
        arguments = com.devcli.policy.SensitiveContentPolicy.safeDisplayArguments(arguments);
    }

    public static ApprovalRequest content(String toolName, String types, String purpose,
                                          String target, boolean redactionAllowed) {
        return content(toolName, types, purpose, target, redactionAllowed, null);
    }

    public static ApprovalRequest content(String toolName, String types, String purpose,
                                          String target, boolean redactionAllowed, String source) {
        return new ApprovalRequest(toolName, "{}", "敏感内容",
                "原文可能包含秘密或个人信息", null, source,
                "敏感类型: " + types + "\n操作目的: " + purpose + "\n发送目标: " + target
                        + "\n只对本次内容有效，不复用任务授权或全部放行；弹窗不展示原文。",
                true, redactionAllowed);
    }

    public static ApprovalRequest hostCommand(String arguments, String approvalId) {
        return hostCommand(arguments, approvalId, null, null);
    }

    public static ApprovalRequest hostCommand(String arguments, String approvalId, String notice, String allowRule) {
        return hostCommand(arguments, approvalId, notice, allowRule, false);
    }

    static ApprovalRequest hostCommand(String arguments, String approvalId, String notice, String allowRule,
                                       boolean taskCommandApprovalAllowed) {
        String hostNotice = "即将在主机执行。\n"
                + "文件工具的配置写保护不能约束此命令；构建脚本也可能执行任意主机代码。";
        if (notice != null) hostNotice += "\n" + notice;
        if (com.devcli.policy.CommandGuard.containsDeletion(arguments)) {
            hostNotice += "\n检测到删除操作，无法可靠统计目标数量及递归范围；恢复依赖已有备份。";
        }
        return new ApprovalRequest("execute_command", arguments, "主机执行",
                "没有操作系统隔离，命令及其子进程可能修改配置或访问网络",
                null, approvalId, hostNotice,
                false, false, true, allowRule, false, taskCommandApprovalAllowed);
    }

    public static ApprovalRequest projectTrust(String project) {
        return new ApprovalRequest("project_trust", "{}", "项目信任", "项目脚本、Hook 和 MCP 可能执行代码",
                null, project, "是否将此项目设为可信？信任允许加载项目的权限规则、Hook 和 MCP 配置。"
                + "\n选择否会保存未信任决定，保留用户级配置。主机命令继续按当前模式和规则审批。",
                false, false, true, null, false, false);
    }
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int BOX_INNER_WIDTH = 58;
    private static final int FIELD_WIDTH = BOX_INNER_WIDTH - 8;  // 为"│  xxx: "留出
    private static final int ARG_LINE_WIDTH = BOX_INNER_WIDTH - 6;
    private static final int MAX_LONG_VALUE_PREVIEW = 120;

    public static ApprovalRequest of(String toolName, String arguments, String suggestion) {
        return of(toolName, arguments, suggestion, null);
    }

    public static ApprovalRequest of(String toolName, String arguments, String suggestion, String callerContext) {
        return of(toolName, arguments, suggestion, callerContext, null);
    }

    public static ApprovalRequest of(String toolName, String arguments, String suggestion, String callerContext,
                                     String sensitiveNotice) {
        return new ApprovalRequest(
                toolName,
                arguments,
                ApprovalPolicy.getDangerLevel(toolName),
                ApprovalPolicy.getRiskDescription(toolName),
                suggestion,
                callerContext,
                sensitiveNotice
        );
    }

    /**
     * 格式化为可读的展示文本
     *
     * 所有 padding 都按"终端显示列宽"计算（CJK / emoji 占 2 列），不再按字符数 pad，
     * 避免中文和 emoji 把右边框挤歪。
     */
    public String toDisplayText() {
        StringBuilder sb = new StringBuilder();
        String border = "─".repeat(BOX_INNER_WIDTH);
        sb.append("┌").append(border).append("┐\n");
        sb.append(formatBoxLine("⚠️  需要审批")).append("\n");
        sb.append("├").append(border).append("┤\n");
        sb.append(formatBoxField("工具", toolName)).append("\n");
        String mcpServer = ApprovalPolicy.mcpServerName(toolName);
        if (mcpServer != null && !mcpServer.isBlank()) {
            sb.append(formatBoxField("MCP server", mcpServer)).append("\n");
        }
        sb.append(formatBoxField("等级", dangerLevel)).append("\n");
        sb.append(formatBoxField("风险", riskDescription)).append("\n");
        if (callerContext != null && !callerContext.isBlank()) {
            sb.append(formatBoxField("来源", callerContext)).append("\n");
        }
        if (sensitiveNotice != null && !sensitiveNotice.isBlank()) {
            sb.append(formatBoxLine("操作提醒:")).append("\n");
            for (String line : sensitiveNotice.split("\\R")) {
                for (String part : wrapByDisplayWidth(line, ARG_LINE_WIDTH)) {
                    sb.append(formatBoxIndented(part)).append("\n");
                }
            }
        }
        sb.append("├").append(border).append("┤\n");
        sb.append(formatBoxLine("参数:")).append("\n");
        for (String line : formatArgs(arguments)) {
            sb.append(formatBoxIndented(line)).append("\n");
        }
        if (suggestion != null && !suggestion.isBlank()) {
            sb.append("├").append(border).append("┤\n");
            sb.append(formatBoxLine("执行理由:")).append("\n");
            for (String line : wrapByDisplayWidth(suggestion, ARG_LINE_WIDTH)) {
                sb.append(formatBoxIndented(line)).append("\n");
            }
        }
        sb.append("└").append(border).append("┘");
        if (commandAllowRule != null) {
            sb.append("\n拟保存到当前项目的规则 ").append(commandAllowRule);
        }
        return sb.toString();
    }

    /**
     * 构造一行："│  {prefix}: {value 按显示宽度 pad}│"
     */
    private String formatBoxField(String prefix, String value) {
        String label = prefix + ": ";
        String safeValue = value == null ? "" : value;
        int used = displayWidth(label) + 2;  // "│  " 占 2 显示列
        int target = BOX_INNER_WIDTH - used;
        String truncated = truncateByDisplayWidth(safeValue, target);
        String padded = padRightByDisplayWidth(truncated, target);
        return "│  " + label + padded + "│";
    }

    /**
     * 构造一行："│  {text}{尾部 pad}│"
     */
    private String formatBoxLine(String text) {
        String safe = text == null ? "" : text;
        int target = BOX_INNER_WIDTH - 2;  // "│  " 前后各占
        String truncated = truncateByDisplayWidth(safe, target);
        String padded = padRightByDisplayWidth(truncated, target);
        return "│  " + padded + "│";
    }

    /**
     * 构造缩进行："│    {text}{尾部 pad}│"（用于参数项 / 执行理由明细）
     */
    private String formatBoxIndented(String text) {
        String safe = text == null ? "" : text;
        int target = BOX_INNER_WIDTH - 4;  // "│    " 前占 4 列
        String truncated = truncateByDisplayWidth(safe, target);
        String padded = padRightByDisplayWidth(truncated, target);
        return "│    " + padded + "│";
    }

    /**
     * JSON-aware 的参数展示：解析为对象逐字段展示 key: value_preview，
     * 对长字符串（通常是 write_file 的 content）展示前若干字符 + 总长度摘要。
     * 解析失败时退回到原始字符串按显示宽度换行。
     */
    private List<String> formatArgs(String args) {
        List<String> lines = new ArrayList<>();
        if (args == null || args.isBlank()) {
            lines.add("(无参数)");
            return lines;
        }
        try {
            JsonNode root = MAPPER.readTree(args);
            if (root.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> it = root.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> entry = it.next();
                    String key = entry.getKey();
                    JsonNode valNode = entry.getValue();
                    if (valNode.isTextual()) {
                        if (hostExecution || "save_memory".equals(toolName)
                                || ("execute_command".equals(toolName) && "command".equals(key))) {
                            // JSON escaping keeps terminal control sequences visible instead of executing them.
                            lines.addAll(wrapByDisplayWidth(key + ": " + valNode.toString(), ARG_LINE_WIDTH));
                            continue;
                        }
                        String v = valNode.asText();
                        if (v.length() > MAX_LONG_VALUE_PREVIEW) {
                            String head = v.substring(0, MAX_LONG_VALUE_PREVIEW)
                                    .replace("\n", "⏎");
                            lines.addAll(wrapByDisplayWidth(
                                    key + ": \"" + head + "...\" (" + v.length() + " 字符)",
                                    ARG_LINE_WIDTH));
                        } else {
                            String v1 = v.replace("\n", "⏎");
                            lines.addAll(wrapByDisplayWidth(key + ": \"" + v1 + "\"", ARG_LINE_WIDTH));
                        }
                    } else {
                        lines.addAll(wrapByDisplayWidth(key + ": " + valNode.toString(), ARG_LINE_WIDTH));
                    }
                }
                if (lines.isEmpty()) {
                    lines.add("(空对象)");
                }
                return lines;
            }
        } catch (Exception ignored) {
            // 非法 JSON，退回到原样展示
        }
        return wrapByDisplayWidth(args.trim(), ARG_LINE_WIDTH);
    }

    /**
     * 计算字符串的终端显示宽度（CJK / 全角 / 常见 emoji 占 2 列，其他占 1 列）。
     */
    static int displayWidth(String s) {
        if (s == null) return 0;
        int w = 0;
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp < 0x20 || cp == 0x7F) {
                continue;  // 控制字符不占列
            }
            if (isWideCodePoint(cp)) {
                w += 2;
            } else {
                w += 1;
            }
        }
        return w;
    }

    private static boolean isWideCodePoint(int cp) {
        // 覆盖主流 CJK、韩文、全角、常见 emoji / 符号范围
        return (cp >= 0x1100 && cp <= 0x115F)      // Hangul Jamo
                || (cp >= 0x2E80 && cp <= 0x9FFF)  // CJK Radicals/统一
                || (cp >= 0xA000 && cp <= 0xA4CF)  // Yi syllables
                || (cp >= 0xAC00 && cp <= 0xD7A3)  // Hangul syllables
                || (cp >= 0xF900 && cp <= 0xFAFF)  // CJK 兼容
                || (cp >= 0xFE30 && cp <= 0xFE4F)  // CJK 兼容符号
                || (cp >= 0xFF00 && cp <= 0xFF60)  // 全角
                || (cp >= 0xFFE0 && cp <= 0xFFE6)
                || (cp >= 0x2600 && cp <= 0x27BF)  // 杂项符号 + dingbats（含部分 emoji）
                || (cp >= 0x1F300 && cp <= 0x1FAFF); // Emoji 主体区间
    }

    /**
     * 按显示宽度 pad 右侧空格到目标列宽；已超出则直接返回。
     */
    static String padRightByDisplayWidth(String s, int targetCols) {
        int w = displayWidth(s);
        if (w >= targetCols) {
            return s;
        }
        return s + " ".repeat(targetCols - w);
    }

    /**
     * 按显示宽度截断，如超出目标列宽则末尾加 "..."。
     */
    static String truncateByDisplayWidth(String s, int targetCols) {
        if (s == null) return "";
        if (displayWidth(s) <= targetCols) {
            return s;
        }
        StringBuilder sb = new StringBuilder();
        int used = 0;
        int reserve = 3;  // "..." 占 3 列
        int i = 0;
        while (i < s.length()) {
            int cp = s.codePointAt(i);
            int cpWidth = isWideCodePoint(cp) ? 2 : 1;
            if (used + cpWidth > targetCols - reserve) {
                break;
            }
            sb.appendCodePoint(cp);
            used += cpWidth;
            i += Character.charCount(cp);
        }
        sb.append("...");
        return sb.toString();
    }

    /**
     * 按显示宽度将一段文本拆成多行，每行不超过 lineWidth 显示列。
     */
    static List<String> wrapByDisplayWidth(String text, int lineWidth) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isBlank()) {
            lines.add("");
            return lines;
        }
        StringBuilder current = new StringBuilder();
        int used = 0;
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            int cpWidth = isWideCodePoint(cp) ? 2 : 1;
            if (used + cpWidth > lineWidth) {
                lines.add(current.toString());
                current.setLength(0);
                used = 0;
            }
            current.appendCodePoint(cp);
            used += cpWidth;
            i += Character.charCount(cp);
        }
        if (current.length() > 0) {
            lines.add(current.toString());
        }
        if (lines.isEmpty()) {
            lines.add("");
        }
        return lines;
    }
}
