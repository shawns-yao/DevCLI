package com.devcli.render;

import com.devcli.hitl.ApprovalRequest;
import com.devcli.hitl.ApprovalResult;
import com.devcli.hitl.HitlHandler;

import java.util.Objects;

/**
 * 与 {@link Renderer} 协作的 HITL 处理器：
 * 只持有交互启用状态，任务批准状态由 SwitchableHitlHandler 维护，
 * 实际审批 UI 委托给 {@link Renderer#promptApproval(ApprovalRequest)}。
 *
 * <p>这样切换渲染器形态（plain / inline）只需要换一个 Renderer 实例，
 * 不影响审批状态语义。
 */
public final class RendererHitlHandler implements HitlHandler {

    private final Renderer renderer;
    private final java.util.function.Function<ApprovalRequest, ApprovalResult> prompt;
    private volatile boolean enabled;

    public RendererHitlHandler(Renderer renderer, boolean enabled) {
        this(renderer, enabled, renderer::promptApproval);
    }

    public RendererHitlHandler(Renderer renderer, boolean enabled,
                               java.util.function.Function<ApprovalRequest, ApprovalResult> prompt) {
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        this.prompt = Objects.requireNonNull(prompt, "prompt");
        this.enabled = enabled;
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    @Override
    public synchronized ApprovalResult requestApproval(ApprovalRequest request) {
        ApprovalResult result = prompt.apply(request);
        if (result == null) {
            return ApprovalResult.reject("渲染器返回 null");
        }
        return result;
    }

    @Override
    public void onTaskGrantAllow(String toolName, String reason) {
        renderer.stream().println("  [授权] " + reason + "，已自动放行（未经过人工审批）");
    }
}
