package com.devcli.tool.command;

import com.devcli.concurrent.CancellationToken;
import com.devcli.policy.PolicyException;
import com.devcli.tool.ToolErrorCode;
import com.devcli.tool.ToolExecutionContext;
import com.devcli.tool.ToolOutput;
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
import java.util.Set;

/** Git 对象与工作区查询。两种调用入口共用同一工作区围栏和只读实现。 */
public final class GitRepositoryQuery {
    public static final int DEFAULT_COMMITS = 5;
    public static final int MAX_COMMITS = 50;
    private static final int MAX_PATHS_PER_GROUP = 200;
    private static final ObjectMapper JSON = new ObjectMapper();

    public enum View { STATUS, LOG, SUMMARY }

    private GitRepositoryQuery() { }

    public static ToolOutput query(Path root, Path cwd, View view, int limit, ToolExecutionContext execution) {
        ToolOutput stopped = interrupted(execution);
        if (stopped != null) return stopped;
        if (!Files.isDirectory(cwd)) {
            return ToolOutput.rejected(ToolErrorCode.INVALID_ARGUMENTS, "Git 查询的工作目录不存在");
        }
        try {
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
                if (view != View.LOG) {
                    addStatus(repository, output, execution);
                    stopped = interrupted(execution);
                    if (stopped != null) return stopped;
                }
                if (view != View.STATUS) addLog(repository, output, limit, execution);
                stopped = interrupted(execution);
                return stopped == null ? ToolOutput.success(output.toString()) : stopped;
            }
        } catch (PolicyException denied) {
            return ToolOutput.rejected(ToolErrorCode.POLICY_DENIED, denied.getMessage());
        } catch (IOException | GitAPIException failure) {
            return ToolOutput.error(ToolErrorCode.EXECUTION_FAILED, "Git 查询失败：" + failure.getMessage(), false);
        }
    }

    static ToolOutput interrupted(ToolExecutionContext execution) {
        var cancellation = execution.cancellation().orElse(null);
        if (cancellation != null) {
            String reason = cancellation.message();
            return cancellation.reason() == CancellationToken.Reason.TIMEOUT
                    ? ToolOutput.timedOut(reason.isBlank() ? "Git 查询期限已到" : reason)
                    : ToolOutput.cancelled(reason.isBlank() ? "Git 查询已取消" : reason);
        }
        return execution.remainingNanos() == 0 ? ToolOutput.timedOut("Git 查询期限已到") : null;
    }

    private static boolean isStopped(ToolExecutionContext execution) {
        return execution.isCancelled() || execution.remainingNanos() == 0;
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
            @Override public boolean isCancelled() { return isStopped(execution); }
            @Override public void showDuration(boolean enabled) { }
        });
        var status = command.call();
        if (isStopped(execution)) return;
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
            for (int i = 0; i < limit && !isStopped(execution); i++) {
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
