package com.devcli.hitl;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * 终端 HITL 审批处理器
 *
 * 在终端展示审批请求，等待用户键盘输入后返回决策。
 *
 * 支持的交互选项：
 *   y / Enter - 批准本次操作
 *   a         - 批准当前任务后续同一工具操作
 *   n         - 拒绝本次操作
 *   s         - 跳过本步骤（SKIPPED）
 *
 * 并发安全：
 *   requestApproval 方法整体 synchronized，确保多 Agent 并行场景下同一时刻只有一个
 *   审批提示活跃，避免 stdout 串扰与 stdin 争抢。
 */
public class TerminalHitlHandler implements HitlHandler {

    private volatile boolean enabled;

    private final BufferedReader in;
    private final PrintStream out;

    public TerminalHitlHandler(boolean enabled) {
        this(enabled,
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)),
                System.out);
    }

    /**
     * 包可见构造器：允许测试注入自定义 stdin / stdout。
     */
    TerminalHitlHandler(boolean enabled, BufferedReader in, PrintStream out) {
        this.enabled = enabled;
        this.in = in;
        this.out = out;
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * 展示审批请求并收集决策；整体 synchronized 以便并发 Agent 调用时序列化。
     */
    @Override
    public synchronized ApprovalResult requestApproval(ApprovalRequest request) {
        boolean sensitivePerCall = request.sensitiveNotice() != null && !request.sensitiveNotice().isBlank();
        // 显著的视觉分隔符，避免审批框被误认为属于上游的"回复"区
        out.println();
        out.println("────────── ⚠️  HITL 审批请求 ──────────");
        if (sensitivePerCall) {
            out.println("⚠️  " + request.sensitiveNotice());
        }
        out.println(request.toDisplayText());

        return promptUntilDecision(request);
    }

    /**
     * 主交互循环：无法识别的输入会重新提示而非默认放行（fail-safe）。
     */
    private ApprovalResult promptUntilDecision(ApprovalRequest request) {
        for (int attempt = 0; attempt < 5; attempt++) {
            out.println();
            boolean sensitivePerCall = request.sensitiveNotice() != null && !request.sensitiveNotice().isBlank();
            if (request.hostExecution()) {
                out.println(request.hostConfirmationOptions());
            } else if (request.singleDecisionOnly()) {
                out.println(request.redactionAllowed()
                        ? "请选择：[y] 单次允许原文  [r] 脱敏后继续  [n/Enter] 拒绝"
                        : "请选择：[y] 单次允许原文  [n/Enter] 拒绝");
            } else if (sensitivePerCall) {
                out.println("请选择操作：[y/Enter] 批准本次  [n] 拒绝  [s] 跳过");
            } else {
                out.println("请选择操作：[y/Enter] 批准  [a] 全部放行  [n] 拒绝  [s] 跳过");
            }
            out.print("> ");
            out.flush();

            String input;
            try {
                input = in.readLine();
            } catch (IOException e) {
                out.println("  [HITL] 读取用户输入失败，保守处理为拒绝");
                return ApprovalResult.reject("读取输入失败: " + e.getMessage());
            }
            if (input == null) {
                out.println("  [HITL] 输入流已关闭，保守处理为拒绝");
                return ApprovalResult.reject("输入流已关闭");
            }

            String normalized = input.trim().toLowerCase();
            if (request.singleDecisionOnly()) {
                if ("p".equals(normalized) && request.commandAllowRule() != null) return ApprovalResult.approvePrefix();
                if ("y".equals(normalized)) return ApprovalResult.approve();
                if ("r".equals(normalized) && request.redactionAllowed()) return ApprovalResult.redact();
                if (normalized.isEmpty() || "n".equals(normalized)) return ApprovalResult.reject("用户拒绝本次操作");
                out.println("请选择单次允许、拒绝或可用的脱敏选项");
                continue;
            }

            // Enter 或 y 等价于批准
            if (normalized.isEmpty() || normalized.equals("y")) {
                out.println("  已批准");
                return ApprovalResult.approve();
            }
            switch (normalized) {
                case "a" -> {
                    if (sensitivePerCall) {
                        out.println("  敏感页面操作不支持全部放行，请选择 y/n/s");
                        continue;
                    }
                    return ApprovalResult.approveAll();
                }
                case "n" -> {
                    out.print("  拒绝原因（可直接回车跳过）：");
                    out.flush();
                    String reason;
                    try {
                        reason = in.readLine();
                    } catch (IOException e) {
                        reason = "";
                    }
                    return ApprovalResult.reject(reason == null ? "" : reason.trim());
                }
                case "s" -> {
                    out.println("  已跳过本次操作");
                    return ApprovalResult.skip();
                }
                default -> out.println("  ❓ 无法识别的选项：'" + input + "'，请输入 y/a/n/s 之一（Enter 等价于 y）");
            }
        }
        out.println("  [HITL] 连续多次无效输入，保守处理为拒绝");
        return ApprovalResult.reject("连续多次无效输入");
    }

    @Override
    public void onTaskGrantAllow(String toolName, String reason) {
        out.println("  [授权] " + reason + "，已自动放行（未经过人工审批）");
    }

}
