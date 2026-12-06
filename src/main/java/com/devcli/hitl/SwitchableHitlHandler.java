package com.devcli.hitl;

import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Delegates HITL interaction to the currently active UI implementation.
 *
 * <p>The registry is created before the UI mode is selected, so this wrapper
 * lets CLI swap renderer-backed handlers without rebuilding the tool registry.
 */
public final class SwitchableHitlHandler implements HitlHandler {

    private volatile HitlHandler delegate;
    private final Set<String> approvedTools = ConcurrentHashMap.newKeySet();
    private final Map<TaskCommand, String> approvedCommands = new ConcurrentHashMap<>();

    record TaskCommand(String runId, Path project, Path cwd, String command) { }

    public SwitchableHitlHandler(HitlHandler delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    public void setDelegate(HitlHandler delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    public HitlHandler getDelegate() {
        return delegate;
    }

    @Override
    public ApprovalResult requestApproval(ApprovalRequest request) {
        boolean perCall = request.singleDecisionOnly()
                || request.sensitiveNotice() != null && !request.sensitiveNotice().isBlank();
        if (!perCall && approvedTools.contains(request.toolName())) return ApprovalResult.approveAll();
        ApprovalResult result = delegate.requestApproval(request);
        if (perCall && result.isApprovedAll() && !request.taskCommandApprovalAllowed()) {
            return ApprovalResult.reject("此操作仅允许单次确认");
        }
        if (!perCall && result.isApprovedAll()) approvedTools.add(request.toolName());
        return result;
    }

    @Override
    public boolean isEnabled() {
        return delegate.isEnabled();
    }

    @Override
    public void setEnabled(boolean enabled) {
        delegate.setEnabled(enabled);
    }

    @Override
    public boolean isApprovedAllByTool(String toolName) {
        return toolName != null && approvedTools.contains(toolName);
    }

    @Override
    public void clearApprovedAll() {
        approvedTools.clear();
        approvedCommands.clear();
    }

    String approvalInTask(TaskCommand command) { return approvedCommands.get(command); }

    void approveInTask(TaskCommand command, String approvalId) { approvedCommands.put(command, approvalId); }

    @Override
    public Set<String> approvedAllTools() {
        return Set.copyOf(approvedTools);
    }

    @Override
    public void clearApprovedAllForServer(String serverName) {
        approvedTools.removeIf(name -> name.startsWith("mcp__" + serverName + "__"));
    }

    @Override
    public void onTaskGrantAllow(String toolName, String reason) {
        delegate.onTaskGrantAllow(toolName, reason);
    }
}
