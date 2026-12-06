package com.devcli.tool.provider;

import com.devcli.policy.PolicyException;
import com.devcli.tool.ToolContract;
import com.devcli.tool.ToolErrorCode;
import com.devcli.tool.ToolExecutionContext;
import com.devcli.tool.ToolOutput;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.StatusCommand;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ProgressMonitor;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.submodule.SubmoduleWalk.IgnoreSubmoduleMode;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.FileTreeIterator;
import org.eclipse.jgit.util.FS;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

public final class GitQueryToolProvider implements ToolProvider {
    public static final String NAME = "git_query";
    private static final int DEFAULT_COMMITS = 5;
    private static final int MAX_COMMITS = 50;
    private static final int MAX_PATHS_PER_GROUP = 200;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public void register(ToolContext context) {
        JsonNode schema = context.createToolParameters(
                new ToolParameter("view", "string", "status 查看工作区，log 查看最近提交，summary 同时查看", true),
                new ToolParameter("cwd", "string", "项目内的 Git 工作目录，默认项目根目录", false),
                new ToolParameter("limit", "integer", "最近提交条数，1–50，默认 5", false));
        var properties = schema.path("properties");
        ((ObjectNode) properties.path("view")).putArray("enum").add("status").add("log").add("summary");
        ((ObjectNode) properties.path("limit")).put("minimum", 1).put("maximum", MAX_COMMITS);
        context.registerTool(ToolContract.Tool.contextualStructured(NAME,
                "只读查询项目 Git 状态与最近提交。查看状态与最近三条提交用 view=summary, limit=3。",
                schema, (args, execution) -> query(context, args, execution), 20));
    }

    /** 让已有的 Shell 拒绝规则同样约束对应的结构化 Git 查询。 */
    public static String equivalentShellQueries(JsonNode args) {
        String view = args.path("view").asText();
        String status = "git status && git status --porcelain && git status --short";
        String log = "git log && git log --oneline -" + args.path("limit").asInt(DEFAULT_COMMITS);
        return switch (view) {
            case "status" -> status;
            case "log" -> log;
            default -> status + " && " + log;
        };
    }

    private static ToolOutput query(ToolContext context, Map<String, String> args, ToolExecutionContext execution) {
        Path root = context.resolveSafePath(".");
        Path cwd = context.resolveSafePath(args.getOrDefault("cwd", "."));
        if (!Files.isDirectory(cwd)) {
            return ToolOutput.rejected(ToolErrorCode.INVALID_ARGUMENTS, "Git 查询的工作目录不存在");
        }
        try {
            execution.throwIfCancelled();
            var fs = FS.DETECTED.newInstance().setGitSystemConfig(null);
            var builder = new FileRepositoryBuilder().setFS(fs).setMustExist(true).findGitDir(cwd.toFile());
            if (builder.getGitDir() == null || !builder.getGitDir().toPath().toRealPath().startsWith(root)) {
                return ToolOutput.rejected(ToolErrorCode.POLICY_DENIED, "当前项目范围内没有可读取的 Git 仓库");
            }
            try (Repository repository = builder.build()) {
                if (repository.isBare() || !repository.getWorkTree().toPath().toRealPath().startsWith(root)
                        || !repository.getCommonDirectory().toPath().toRealPath().startsWith(root)) {
                    return ToolOutput.rejected(ToolErrorCode.POLICY_DENIED, "Git 工作区或元数据目录超出项目范围");
                }
                ObjectNode output = JSON.createObjectNode();
                String view = args.get("view");
                if (!"log".equals(view)) addStatus(repository, output, execution);
                if (!"status".equals(view)) {
                    int limit = Integer.parseInt(args.getOrDefault("limit", Integer.toString(DEFAULT_COMMITS)));
                    addLog(repository, output, limit, execution);
                }
                execution.throwIfCancelled();
                return ToolOutput.success(output.toString());
            }
        } catch (IOException | GitAPIException failure) {
            return ToolOutput.error(ToolErrorCode.EXECUTION_FAILED, "Git 查询失败：" + failure.getMessage(), false);
        }
    }

    private static void addStatus(Repository repository, ObjectNode output, ToolExecutionContext execution)
            throws GitAPIException {
        StatusCommand command = new Git(repository).status()
                .setIgnoreSubmodules(IgnoreSubmoduleMode.DIRTY)
                .setWorkingTreeIt(new ReadOnlyTree(repository));
        command.setProgressMonitor(new ProgressMonitor() {
            @Override public void start(int totalTasks) { }
            @Override public void beginTask(String title, int totalWork) { }
            @Override public void update(int completed) { }
            @Override public void endTask() { }
            @Override public boolean isCancelled() { return execution.isCancelled(); }
            @Override public void showDuration(boolean enabled) { }
        });
        var status = command.call();
        execution.throwIfCancelled();
        var state = output.putObject("status");
        state.put("submodule_status", "commit_only");
        var staged = state.putObject("staged");
        paths(staged, "added", status.getAdded());
        paths(staged, "changed", status.getChanged());
        paths(staged, "removed", status.getRemoved());
        paths(state, "modified", status.getModified());
        paths(state, "missing", status.getMissing());
        paths(state, "untracked", status.getUntracked());
        paths(state, "conflicting", status.getConflicting());
    }

    private static void paths(ObjectNode target, String name, Set<String> paths) {
        var group = target.putObject(name);
        group.put("count", paths.size());
        var items = group.putArray("paths");
        paths.stream().sorted().limit(MAX_PATHS_PER_GROUP).forEach(items::add);
    }

    private static void addLog(Repository repository, ObjectNode output, int limit, ToolExecutionContext execution)
            throws IOException {
        var commits = output.putArray("commits");
        var head = repository.resolve(Constants.HEAD);
        if (head == null) return;
        try (var walk = new RevWalk(repository)) {
            walk.markStart(walk.parseCommit(head));
            for (int i = 0; i < limit; i++) {
                execution.throwIfCancelled();
                var commit = walk.next();
                if (commit == null) break;
                commits.addObject().put("id", commit.name()).put("subject", commit.getShortMessage());
            }
        }
    }

    private static final class ReadOnlyTree extends FileTreeIterator {
        private final FS fs;

        ReadOnlyTree(Repository repository) {
            super(repository);
            fs = repository.getFS();
        }

        private ReadOnlyTree(ReadOnlyTree parent) {
            super(parent, parent.getEntryFile(), parent.fs);
            fs = parent.fs;
        }

        @Override protected AbstractTreeIterator enterSubtree() {
            return new ReadOnlyTree(this);
        }

        @Override public String getCleanFilterCommand() throws IOException {
            if (super.getCleanFilterCommand() != null) {
                throw new PolicyException("当前 Git 状态查询涉及外部文件过滤器，需确认主机命令后查看");
            }
            return null;
        }
    }
}
