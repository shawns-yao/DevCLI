package com.devcli.tool.provider;

import com.devcli.tool.ToolContract;
import com.devcli.tool.ToolErrorCode;
import com.devcli.tool.ToolOutput;
import com.devcli.tool.ToolRegistry;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

public final class GrepToolProvider implements ToolProvider {
    private static final int DEFAULT_LIMIT = 100;
    private static final int MAX_LIMIT = 500;
    private static final int MAX_CONTEXT_LINE_CHARS = 240;
    private static final long MAX_FILE_BYTES = 1_000_000;

    @Override
    public void register(ToolContext context) {
        context.registerTool(ToolContract.Tool.structured(
                "grep_code",
                "实时精确搜索当前工作区文件内容；适合类名、方法名、配置键、错误文本等精确定位，不依赖 RAG 索引。"
                        + "默认按 .gitignore 过滤，显式传入被忽略目录时会按该目录直扫。",
                context.createToolParameters(
                        new ToolParameter("pattern", "string", "要搜索的文本或正则表达式", true),
                        new ToolParameter("path", "string", "可选搜索路径，默认当前项目根", false),
                        new ToolParameter("regex", "boolean", "是否按正则表达式搜索，默认 true", false),
                        new ToolParameter("case_sensitive", "boolean", "是否区分大小写，默认 true", false),
                        new ToolParameter("limit", "integer", "最大返回匹配行数，默认 100，上限 500", false),
                        new ToolParameter("context_lines", "integer", "返回每处匹配前后各 0–3 行，默认 0", false)
                ),
                args -> grep(args, context)
        ));
    }

    private ToolOutput grep(Map<String, String> args, ToolContext context) {
        String pattern = args.get("pattern");
        if (pattern == null || pattern.isBlank()) {
            return ToolOutput.error(ToolErrorCode.INVALID_ARGUMENTS,
                    "grep_code 失败: pattern 不能为空", false);
        }
        Path start = context.resolveSafePath(args.getOrDefault("path", "."));
        if (!context.executionEnvironment().exists(start)) {
            return ToolOutput.error(ToolErrorCode.EXECUTION_FAILED,
                    "grep_code 未找到路径: " + args.getOrDefault("path", "."), false);
        }

        boolean regex = parseBoolean(args.get("regex"), true);
        boolean caseSensitive = parseBoolean(args.get("case_sensitive"), true);
        int limit = parseLimit(args.get("limit"));
        int contextLines = Integer.parseInt(args.getOrDefault("context_lines", "0"));
        Pattern compiled = null;
        String plainNeedle = pattern;
        if (regex) {
            try {
                int flags = caseSensitive ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
                compiled = Pattern.compile(pattern, flags);
            } catch (PatternSyntaxException e) {
                return ToolOutput.error(ToolErrorCode.INVALID_ARGUMENTS,
                        "grep_code 失败: 正则表达式无效: " + e.getMessage(), false);
            }
        } else if (!caseSensitive) {
            plainNeedle = pattern.toLowerCase(Locale.ROOT);
        }

        Path root = projectRoot(context.projectPath());
        List<Path> files = context.executionEnvironment().findFiles(root, start);

        List<String> output = new ArrayList<>();
        int remaining = limit;
        for (Path file : files) {
            if (!withinSizeLimit(file, context)) {
                continue;
            }
            List<String> lines;
            try {
                lines = context.executionEnvironment().readString(file).lines().toList();
            } catch (IOException | RuntimeException ignored) {
                continue;
            }
            Set<Integer> matches = new LinkedHashSet<>();
            for (int i = 0; i < lines.size() && matches.size() < remaining; i++) {
                String line = lines.get(i);
                boolean found = compiled == null
                        ? plainMatch(line, plainNeedle, caseSensitive)
                        : compiled.matcher(line).find();
                if (found) matches.add(i);
            }
            if (matches.isEmpty()) continue;
            appendMatches(output, relative(root, file), lines, matches, contextLines);
            remaining -= matches.size();
            if (remaining == 0) break;
        }
        return ToolOutput.success(output.isEmpty() ? "(no matches)" : String.join("\n", output));
    }

    private void appendMatches(List<String> output, String path, List<String> lines,
                               Set<Integer> matches, int contextLines) {
        int next = 0;
        for (int match : matches) {
            int from = Math.max(next, match - contextLines);
            int end = Math.min(lines.size(), match + contextLines + 1);
            for (int i = from; i < end; i++) {
                String line = lines.get(i).strip();
                if (matches.contains(i)) {
                    output.add(path + ":" + (i + 1) + ": " + line);
                } else {
                    String preview = line.length() > MAX_CONTEXT_LINE_CHARS
                            ? "[相邻行过长，请使用 read_file 核对]" : line;
                    output.add(path + "-" + (i + 1) + "- " + preview);
                }
            }
            next = end;
        }
    }

    private boolean withinSizeLimit(Path file, ToolContext context) {
        try {
            return context.executionEnvironment().size(file) <= MAX_FILE_BYTES;
        } catch (IOException e) {
            return false;
        }
    }

    private boolean plainMatch(String line, String pattern, boolean caseSensitive) {
        if (caseSensitive) {
            return line.contains(pattern);
        }
        return line.toLowerCase(Locale.ROOT).contains(pattern);
    }

    private boolean parseBoolean(String raw, boolean defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(raw);
    }

    private int parseLimit(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_LIMIT;
        }
        try {
            return Math.max(1, Math.min(Integer.parseInt(raw), MAX_LIMIT));
        } catch (NumberFormatException ignored) {
            return DEFAULT_LIMIT;
        }
    }

    private Path projectRoot(String projectPath) {
        Path root = Path.of(projectPath).toAbsolutePath().normalize();
        try {
            return root.toRealPath();
        } catch (IOException ignored) {
            return root;
        }
    }

    private String relative(Path root, Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        try {
            normalized = normalized.toRealPath();
        } catch (IOException ignored) {
        }
        try {
            return root.relativize(normalized).toString().replace('\\', '/');
        } catch (IllegalArgumentException e) {
            return normalized.toString().replace('\\', '/');
        }
    }
}
