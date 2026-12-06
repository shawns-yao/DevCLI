package com.devcli.hitl;

import java.io.IOException;

/**
 * 权限分类器：判定一次工具调用该不该被阻止。
 *
 * <p>只接收规则、项目编辑和强制人工确认处理后仍未决的动作。主机命令还要求项目已信任。
 * 分类器区分放行、需要人工确认和禁止，不改变会话权限模式。</p>
 *
 * <p>普通任务操作默认允许，需要额外授权的风险动作请求单次确认，禁止动作直接拒绝。
 * 用户配置的 hard_deny / soft_deny 不由分类器解除。
 * 用户意图是最终信号，因此输入必须包含可信意图上下文：意图只能从真实用户消息里读出来。</p>
 *
 * <p>上下文先由 {@link TrustedIntentContext} 收窄：Assistant 自述、工具结果、系统注入、插件内容
 * 和委派报告均不进入分类器，避免把不可信文本当成授权证据。</p>
 */
public interface PermissionClassifier {

    /**
     * 待判断的动作。
     *
     * <p>字段是判定所需的最小集：工具名、参数、项目路径、当前模式、可信意图上下文与用户规则全集。</p>
     *
     * <p>上下文与规则都是必填的；没有规则时传 {@code PermissionRuleSet.EMPTY}。</p>
     */
    record Request(String toolName, String argumentsJson, String projectPath, String mode,
                   String intentContext, com.devcli.policy.PermissionRuleSet rules) {
        public Request {
            java.util.Objects.requireNonNull(intentContext, "intentContext");
            java.util.Objects.requireNonNull(rules, "rules");
        }
    }

    enum Decision { ALLOW, ASK, DENY }

    record Verdict(Decision decision, String reason) {
        public Verdict {
            reason = reason == null ? "" : reason;
        }

        public static Verdict deny(String reason) {
            return new Verdict(Decision.DENY, reason);
        }

        public static Verdict ask(String reason) {
            return new Verdict(Decision.ASK, reason);
        }

        /** 自动放行保留具体理由，用于审计和用户可见提示。 */
        public static Verdict allow(String reason) {
            return new Verdict(Decision.ALLOW, reason);
        }
    }

    /**
     * 判断一次动作。
     *
     * @throws IOException 调用失败、超时或响应不可解析；交互入口仅对本次动作请求确认，无审批通道则拒绝。
     */
    Verdict classify(Request request) throws IOException;

    /**
     * 一次判定可能占用的最长时间；返回 0 表示实现没有声明固定预算。
     * 调用方用它在启动请求前检查工具剩余期限。
     *
     * <p>预算不足以完成判定时不启动模型请求，改为本次人工确认。默认实现取 30 秒，见
     * {@link LlmPermissionClassifier}。</p>
     */
    default long decisionTimeoutMillis() {
        return 0L;
    }
}
