package com.devcli.tool.command;

import com.devcli.tool.ToolExecutionContext;
import com.devcli.tool.ToolOutput;
import com.devcli.tool.command.GitRepositoryQuery.View;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 识别可用原生 Git 查询完成的常见命令。计划只保存操作和数量。 */
public final class GitReadOnlyCommand {
    public static final String PLAN_ATTRIBUTE = "git.read_only.plan";
    private static final int MAX_STEPS = 6;
    private static final Pattern STATUS =
            Pattern.compile("git[ \\t]+status(?:[ \\t]+(?:--porcelain(?:=v1)?|--short|-s))?");
    private static final Pattern LOG = Pattern.compile(
            "git[ \\t]+log[ \\t]+(?:--oneline[ \\t]+(?:-|-n[ \\t]+|--max-count=)([1-9][0-9]?)"
                    + "|-([1-9][0-9]?)[ \\t]+--oneline)");
    private static final String STATUS_ALIASES =
            "git status && git status --porcelain && git status --porcelain=v1 && git status --short && git status -s";

    private enum Kind { STATUS, LOG, SEPARATOR }

    private record Step(Kind kind, int limit) { }

    private final List<Step> steps;

    private GitReadOnlyCommand(List<Step> steps) {
        this.steps = List.copyOf(steps);
    }

    public static GitReadOnlyCommand parse(String command) {
        if (command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0) return null;
        String[] segments = command.split("&&", MAX_STEPS + 1);
        if (segments.length > MAX_STEPS) return null;
        List<Step> steps = new ArrayList<>(segments.length);
        for (String segment : segments) {
            String candidate = segment.strip();
            if (STATUS.matcher(candidate).matches()) {
                steps.add(new Step(Kind.STATUS, 0));
                continue;
            }
            if (candidate.matches("echo[ \\t]+(?:---|\"---\"|'---')")) {
                steps.add(new Step(Kind.SEPARATOR, 0));
                continue;
            }
            var log = LOG.matcher(candidate);
            if (!log.matches()) return null;
            int count = Integer.parseInt(log.group(1) == null ? log.group(2) : log.group(1));
            if (count > GitRepositoryQuery.MAX_COMMITS) return null;
            steps.add(new Step(Kind.LOG, count));
        }
        return steps.stream().anyMatch(step -> step.kind() != Kind.SEPARATOR)
                ? new GitReadOnlyCommand(steps) : null;
    }

    public ToolOutput execute(Path root, Path cwd, ToolExecutionContext execution) {
        StringBuilder output = new StringBuilder();
        for (var step : steps) {
            ToolOutput interrupted = GitRepositoryQuery.interrupted(execution);
            if (interrupted != null) return interrupted;
            if (step.kind() == Kind.SEPARATOR) {
                output.append("---\n");
                continue;
            }
            View view = step.kind() == Kind.STATUS ? View.STATUS : View.LOG;
            ToolOutput result = GitRepositoryQuery.query(root, cwd, view, step.limit(), execution);
            if (!result.isSuccess()) return result;
            output.append(result.text()).append('\n');
        }
        return ToolOutput.success(output.toString());
    }

    public String ruleAliases() {
        return steps.stream().filter(step -> step.kind() != Kind.SEPARATOR)
                .map(step -> ruleAliases(step.kind() == Kind.STATUS ? View.STATUS : View.LOG, step.limit()))
                .distinct().collect(java.util.stream.Collectors.joining(" && "));
    }

    public static String ruleAliases(View view, int limit) {
        String log = "git log && git log --oneline -" + limit + " && git log -" + limit + " --oneline"
                + " && git log --oneline -n " + limit + " && git log --oneline --max-count=" + limit;
        return switch (view) {
            case STATUS -> STATUS_ALIASES;
            case LOG -> log;
            case SUMMARY -> STATUS_ALIASES + " && " + log;
        };
    }
}
