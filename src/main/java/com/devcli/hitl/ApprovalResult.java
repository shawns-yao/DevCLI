package com.devcli.hitl;

/**
 * 审批结果 - 用户对一次工具调用审批的决策
 *
 * 决策类型：
 * - APPROVED:      批准执行，使用原始参数
 * - APPROVED_ALL:  批准本次任务的重复操作，范围由请求限定为同一工具或同一命令和目录
 * - REJECTED:      拒绝执行，Agent 收到拒绝通知后可重新规划
 * - SKIPPED:       跳过本步骤，继续后续操作
 */
public record ApprovalResult(
        Decision decision,
        String reason
) {
    public enum Decision {
        APPROVED,
        APPROVED_ALL,
        APPROVED_PREFIX,
        REJECTED,
        REDACTED,
        SKIPPED
    }

    public static ApprovalResult approve() {
        return new ApprovalResult(Decision.APPROVED, null);
    }

    public static ApprovalResult approveAll() {
        return new ApprovalResult(Decision.APPROVED_ALL, null);
    }

    public static ApprovalResult approvePrefix() {
        return new ApprovalResult(Decision.APPROVED_PREFIX, null);
    }

    public static ApprovalResult reject(String reason) {
        return new ApprovalResult(Decision.REJECTED, reason);
    }

    public static ApprovalResult skip() {
        return new ApprovalResult(Decision.SKIPPED, null);
    }

    public static ApprovalResult redact() {
        return new ApprovalResult(Decision.REDACTED, null);
    }

    public boolean isRedacted() {
        return decision == Decision.REDACTED;
    }

    public boolean isApproved() {
        return decision == Decision.APPROVED || decision == Decision.APPROVED_ALL
                || decision == Decision.APPROVED_PREFIX;
    }

    public boolean isApprovedAll() {
        return decision == Decision.APPROVED_ALL;
    }

    public boolean isRejected() {
        return decision == Decision.REJECTED;
    }

    public boolean isSkipped() {
        return decision == Decision.SKIPPED;
    }

}
