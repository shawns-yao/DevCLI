package com.devcli.hitl;

import static com.devcli.tool.ToolContract.*;
import com.devcli.browser.BrowserCheckResult;
import com.devcli.concurrent.CancellationContext;
import com.devcli.policy.AuditLog;
import com.devcli.policy.PermissionEvaluator;
import com.devcli.policy.PermissionMode;
import com.devcli.policy.PermissionRuleSet;
import com.devcli.tool.ToolErrorCode;
import com.devcli.tool.ToolExecutionPipeline;
import com.devcli.tool.ResourceLeaseMaintenance;
import com.devcli.tool.ToolOutput;
import com.devcli.tool.ToolRegistry;
import com.devcli.tool.command.DefaultCommandExecutionService;
import com.devcli.tool.command.GitReadOnlyCommand;
import com.devcli.tool.command.HostWarnCommandPolicy;
import com.devcli.tool.provider.DeleteFilesTool;
import com.devcli.tool.provider.GitQueryToolProvider;
import com.devcli.config.ConfigResolver;
import com.devcli.policy.CommandGuard;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 在统一工具执行管线的 HITL 阶段插入人工审批。
 */
public class HitlToolRegistry extends ToolRegistry {
    private final HitlHandler hitlHandler;
    private final int deleteApprovalThreshold = ConfigResolver.intValue(
            "devcli.delete.approval.threshold", "DEVCLI_DELETE_APPROVAL_THRESHOLD", 50, 1, 500);
    private final ReentrantLock approvalLock;
    /** 用户规则层；空集合表示没有规则，审批链行为与未引入规则时完全一致。 */
    private volatile PermissionRuleSet permissionRules = PermissionRuleSet.EMPTY;
    private com.devcli.config.ProjectPermissionsStore projectPermissions;
    private String permissionProject;
    private java.nio.file.Path permissionRoot;

    public HitlToolRegistry withProjectPermissions(com.devcli.config.ProjectPermissionsStore store, String project) {
        projectPermissions = store;
        permissionProject = project;
        permissionRoot = contextProjectRoot();
        return this;
    }

    private boolean trustedProject() {
        return projectPermissions != null && permissionRoot.equals(contextProjectRoot())
                && projectPermissions.isTrusted(permissionProject);
    }

    private PermissionRuleSet effectiveRules() {
        if (projectPermissions == null || !permissionRoot.equals(contextProjectRoot())) return permissionRules;
        var allow = new java.util.ArrayList<>(permissionRules.allow());
        allow.addAll(com.devcli.policy.PermissionRule.parseAll(projectPermissions.allowRules(permissionProject)));
        return new PermissionRuleSet(permissionRules.hardDeny(), permissionRules.softDeny(), allow, permissionRules.environment());
    }

    private PermissionRuleSet classifierRules(String tool) {
        var rules = effectiveRules();
        if (com.devcli.policy.ToolResourceSlot.of(tool) != com.devcli.policy.ToolResourceSlot.COMMAND) return rules;
        return new PermissionRuleSet(rules.hardDeny(), rules.softDeny(), rules.allow().stream()
                .filter(com.devcli.policy.CommandPermissionRules::isNarrow).toList(), rules.environment());
    }
    /**
     * 权限模式；默认逐个询问。
     *
     * <p>用持有者而不是普通字段，是因为模式可以在会话中途由 {@code /mode} 切换，而项目 fork 是
     * 新建实例——复制值会让已存在的 fork 停留在旧模式上。fork 与根注册表共享同一个持有者，
     * 切换立即对全部 fork 生效。</p>
     */
    private java.util.concurrent.atomic.AtomicReference<PermissionMode> permissionMode =
            new java.util.concurrent.atomic.AtomicReference<>(PermissionMode.DEFAULT);
    /**
     * 权限分类器；{@code null} 表示未装配。
     *
     * <p>未装配时未决动作转为单次确认；无审批通道则拒绝。</p>
     */
    private volatile PermissionClassifier permissionClassifier;
    /**
     * 可信意图上下文来源。默认空上下文。
     *
     * <p>用 {@link java.util.function.Supplier} 而不是固定字符串：历史在会话中持续增长，
     * 装配时取一次会让分类器永远看到启动那一刻的空历史。与分类器一样是启动装配一次、之后只读。</p>
     *
     * <p>返回文本必须由 {@link TrustedIntentContext} 过滤并中和。</p>
     */
    private volatile java.util.function.Supplier<String> trustedIntentContext =
            TrustedIntentContext::empty;
    /** 审批判定所需的路径能力：策略边界解析 + 项目相对键。 */
    private final ApprovalGate.PathScope approvalPathScope = new ApprovalPaths(this);

    private static final class ApprovalPaths implements ApprovalGate.PathScope {
        private final HitlToolRegistry registry;

        private ApprovalPaths(HitlToolRegistry registry) {
            this.registry = registry;
        }

        @Override
        public java.nio.file.Path resolve(String path) {
            return registry.resolveSafePath(path);
        }

        @Override
        public String relativeKey(String path) {
            return registry.projectRelativePathOrNull(path);
        }
    }

    public HitlToolRegistry(HitlHandler hitlHandler) {
        this(hitlHandler, new ReentrantLock(true));
    }

    public static HitlToolRegistry nonInteractive() {
        return new HitlToolRegistry(new HitlHandler() {
            public ApprovalResult requestApproval(ApprovalRequest request) {
                return ApprovalResult.reject("无交互模式无法取得单次审批");
            }

            public boolean isEnabled() { return false; }

            public void setEnabled(boolean enabled) { }
        }).withPermissionMode(PermissionMode.AUTO);
    }

    /**
     * 装配用户规则层。默认空集合，此时规则层完全不参与判定。
     *
     * <p>在启动装配阶段调用一次；项目 fork 继承同一份规则集。</p>
     */
    public HitlToolRegistry withPermissionRules(PermissionRuleSet rules) {
        this.permissionRules = rules == null ? PermissionRuleSet.EMPTY : rules;
        return this;
    }

    /**
     * 装配权限模式。默认 {@link PermissionMode#DEFAULT}，即未命中规则时逐个询问。
     *
     * <p>启动时装配一次，之后由 {@code /mode} 随时切换；项目 fork 共享同一个持有者。</p>
     */
    public HitlToolRegistry withPermissionMode(PermissionMode mode) {
        PermissionMode effective = mode == null ? PermissionMode.DEFAULT : mode;
        this.permissionMode.set(effective);
        return this;
    }

    /** 当前权限模式。 */
    public PermissionMode currentPermissionMode() {
        return permissionMode.get();
    }

    /**
     * 装配权限分类器，供 {@code auto} 模式使用。
     *
     * <p>未装配时仅对未决动作请求人工确认，不改变会话模式。</p>
     */
    public HitlToolRegistry withPermissionClassifier(PermissionClassifier classifier) {
        this.permissionClassifier = classifier;
        return this;
    }

    /**
     * 装配可信意图上下文来源，供 {@code auto} 模式下的分类器判定用户意图。
     *
     * <p>不装配时分类器收到空历史，也就是「没有任何用户意图证据」，判定会更偏阻止——
     * 这与「缺一个判定来源只能收紧」的取向一致，不会因为漏接线而静默放宽。</p>
     *
     * <p>装配方必须传经 {@link TrustedIntentContext#render()} 处理的文本。</p>
     */
    public HitlToolRegistry withTrustedIntentContext(java.util.function.Supplier<String> context) {
        this.trustedIntentContext = context == null
                ? TrustedIntentContext::empty
                : context;
        return this;
    }

    /** 后台子任务只使用派发时的可信意图，后续用户回合不会扩大其授权。 */
    public void freezeTrustedIntentContext() {
        try {
            String snapshot = trustedIntentContext.get();
            trustedIntentContext = () -> snapshot;
        } catch (TrustedIntentContext.IncompleteContextException unavailable) {
            trustedIntentContext = () -> { throw unavailable; };
        }
    }

    private HitlToolRegistry(HitlHandler hitlHandler, ReentrantLock approvalLock) {
        super();
        this.hitlHandler = hitlHandler;
        this.approvalLock = approvalLock;
    }

    /**
     * @param sharedMode 与根注册表共享的模式持有者；{@code null} 表示新建一个（根注册表用）
     */
    private HitlToolRegistry(HitlHandler hitlHandler,
                             ResourceLeaseMaintenance maintenance,
                             ReentrantLock approvalLock,
                             java.util.concurrent.atomic.AtomicReference<PermissionMode> sharedMode) {
        super(maintenance);
        this.hitlHandler = hitlHandler;
        this.approvalLock = approvalLock;
        if (sharedMode != null) {
            this.permissionMode = sharedMode;
        }
    }

    @Override
    protected void onMcpToolsChanged(String serverName) {
        if (hitlHandler != null) hitlHandler.clearApprovedAllForServer(serverName);
    }

    @Override
    protected ToolOutput reviewToolApproval(ToolExecutionPipeline.Context context, ToolExecutionPipeline.Chain chain) {
        String name = context.name();
        boolean approvalRequired = requiresApproval(name);
        boolean commandTool = toolEffect(name) == ToolEffect.HOST_PROCESS;
        boolean host = commandTool && commandExecutesOnHost();
        var args = parsedArgumentsOf(context);
        var gitPlan = context.attribute(GitReadOnlyCommand.PLAN_ATTRIBUTE, GitReadOnlyCommand.class);
        String command = commandTool ? args.path("command").asText() : "";
        if (host) context.putAttribute("approval.project", getProjectPath());
        ApprovalGate.Result gate = ApprovalGate.decide(name, args, currentTaskGrant(), approvalPathScope);
        if (gate.decision() == ApprovalGate.Decision.DENY) return denyPolicy(context, gate.reason());

        PermissionRuleSet activeRules = effectiveRules();
        // 主机规则始终要求明确的命令范围；auto 的其他命令同样丢弃过宽 allow。
        PermissionEvaluator.Result rules = PermissionEvaluator.evaluate(name,
                ApprovalGate.resourceValues(name, args, approvalPathScope), activeRules,
                host || currentPermissionMode() == PermissionMode.AUTO);
        if (rules.outcome() == PermissionEvaluator.Outcome.HARD_DENY) return denyPolicy(context, rules.reason());
        if (GitQueryToolProvider.NAME.equals(name)) {
            rules = restrictRules(rules, "execute_command", java.util.List.of(
                    GitQueryToolProvider.equivalentShellQueries(args)), activeRules);
        } else if (gitPlan != null) {
            rules = restrictRules(rules, "execute_command", java.util.List.of(gitPlan.ruleAliases()), activeRules);
            rules = restrictRules(rules, GitQueryToolProvider.NAME, java.util.List.of(), activeRules);
        }
        if (rules.outcome() == PermissionEvaluator.Outcome.HARD_DENY) return denyPolicy(context, rules.reason());

        if (mcpDefinitionNeedsApproval(context)) {
            return askOrDeny(context, chain, "MCP 描述、schema 或 annotations 已变化，必须重新单次确认。\n"
                    + activeMcpDefinitionNotice(context));
        }

        BrowserCheckResult browser = checkBrowserTool(name, context.argumentsJson(), true);
        if (browser.blocked()) return chain.proceed(context);
        if (browser.requiresPerCallApproval()) return askOrDeny(context, chain, browser.sensitiveNotice());

        boolean allowedByRules = rules.outcome() == PermissionEvaluator.Outcome.ALLOW;
        boolean authorized = allowedByRules || gate.decision() == ApprovalGate.Decision.ALLOW;
        DeleteFilesTool.Plan deletion = context.attribute(DeleteFilesTool.PLAN_ATTRIBUTE, DeleteFilesTool.Plan.class);
        if (deletion != null && (deletion.changes().size() >= deleteApprovalThreshold || !authorized)) {
            return askOrDeny(context, chain, deletion.notice());
        }
        if (commandTool && CommandGuard.containsDeletion(command)) {
            return askOrDeny(context, chain, "检测到命令删除操作，必须单次确认；无法可靠统计目标数量及递归范围。优先使用 delete_files 提供明确文件清单。");
        }
        if ("revert_turn".equals(name)) {
            return askOrDeny(context, chain, "工作区回滚会批量覆盖当前文件，必须单次人工确认。");
        }
        if (mcpToolRequiresPerCallApproval(name)) return askOrDeny(context, chain, mcpToolApprovalNotice(name));
        if (rules.outcome() == PermissionEvaluator.Outcome.SOFT_DENY) return askOrDeny(context, chain, rules.reason());
        if (gitPlan != null) {
            context.putAttribute(PIPELINE_APPROVAL_SOURCE, "git_read_query");
            hitlHandler.onTaskGrantAllow(name, "已使用工作区内只读 Git 查询");
            return chain.proceed(context);
        }
        if (host && !trustedProject()) {
            return askOrDeny(context, chain, "当前项目尚未信任，主机命令仅允许本次确认。构建脚本可能执行任意主机代码。");
        }
        if (authorized) {
            context.putAttribute(PIPELINE_APPROVAL_SOURCE, allowedByRules ? "permission_rule" : "task_grant");
            hitlHandler.onTaskGrantAllow(name, allowedByRules ? rules.reason() : gate.reason());
            return chain.proceed(context);
        }
        boolean localHostCommand = host && currentToolAccessScope() == ToolAccessScope.FULL
                && executionEnvironment().commands() instanceof DefaultCommandExecutionService;
        if (localHostCommand && !HostWarnCommandPolicy.gitMetadataQuery(command).isEmpty()) {
            context.putAttribute(PIPELINE_APPROVAL_SOURCE, "git_metadata_query");
            hitlHandler.onTaskGrantAllow(name, "已放行可信项目的 Git 元数据查询");
            return chain.proceed(context);
        }
        if (!approvalRequired) return chain.proceed(context);
        if (currentPermissionMode().autoAllows(name)) {
            context.putAttribute(PIPELINE_APPROVAL_SOURCE, "permission_mode");
            hitlHandler.onTaskGrantAllow(name, currentPermissionMode().autoAllowReason());
            return chain.proceed(context);
        }
        var taskCommand = localHostCommand ? repeatableTaskCommand(context, command) : null;
        if (taskCommand != null) {
            var approvals = (SwitchableHitlHandler) hitlHandler;
            String approvalId = approvals.approvalInTask(taskCommand);
            if (approvalId != null) {
                context.putAttribute(PIPELINE_APPROVAL_ID, approvalId);
                context.putAttribute(PIPELINE_APPROVAL_SOURCE, "task_command_approval");
                context.putAttribute("approval.cwd", taskCommand.cwd());
                hitlHandler.onTaskGrantAllow(name, "已批准本任务在相同目录重复执行该命令");
                return chain.proceed(context);
            }
        }
        if (currentPermissionMode() == PermissionMode.AUTO) {
            try {
                context.putAttribute("approval.trusted.intent", trustedIntentContext.get());
            } catch (TrustedIntentContext.IncompleteContextException incomplete) {
                context.putAttribute("approval.intent.incomplete", Boolean.TRUE);
                return askOrDeny(context, chain, incomplete.getMessage(), false, taskCommand);
            }
        }
        if (!host && hitlHandler.isApprovedAllByTool(name)) {
            context.putAttribute(PIPELINE_APPROVAL_SOURCE, "hitl_reused");
            return chain.proceed(context);
        }
        return askOrClassify(context, chain, host ? gate.reason() : null, taskCommand);
    }

    private static PermissionEvaluator.Result restrictRules(PermissionEvaluator.Result current, String name,
                                                             java.util.List<String> values, PermissionRuleSet rules) {
        if (current.outcome() == PermissionEvaluator.Outcome.HARD_DENY) return current;
        var related = PermissionEvaluator.evaluate(name, values, rules, true);
        return related.outcome() == PermissionEvaluator.Outcome.HARD_DENY
                || related.outcome() == PermissionEvaluator.Outcome.SOFT_DENY ? related : current;
    }

    private SwitchableHitlHandler.TaskCommand repeatableTaskCommand(ToolExecutionPipeline.Context context,
                                                                   String command) {
        var run = CancellationContext.currentRun();
        if (run == null || !(hitlHandler instanceof SwitchableHitlHandler)
                || !HostWarnCommandPolicy.canRepeatAfterApproval(command)) return null;
        var cwd = resolveSafePath(parsedArgumentsOf(context).path("cwd").asText("."));
        return new SwitchableHitlHandler.TaskCommand(run.runId(), resolveSafePath("."), cwd, command);
    }

    private ToolOutput denyPolicy(ToolExecutionPipeline.Context context, String reason) {
        recordToolAudit(AuditLog.AuditEntry.denyByPolicy(context.name(), context.argumentsJson(), reason, 0), context);
        return ToolOutput.rejected(ToolErrorCode.POLICY_DENIED, "[策略] 已拒绝：" + reason);
    }

    /**
     * 需要「问」的出口：模式收口、或审批通道不可用时一律改为拒绝。
     *
     * <p>所有询问路径都收敛到这里，是为了让 {@code dontAsk} 只需实现一次。
     * WorkBuddy 的语义是「把最后得到的 ask 改写成 deny」，因此凡是会走到询问的动作都要经过这里，
     * 包括非 auto 模式下的 {@code soft_deny} 规则、删除阈值与命令删除确认。</p>
     *
     * <p>审批通道不可用时失败关闭，而不是继续询问：{@code requestApproval} 在处理器关闭后
     * 仍然会去读 stdin，静默阻塞比拒绝更难排查。</p>
     */
    private ToolOutput askOrDeny(ToolExecutionPipeline.Context context,
                                 ToolExecutionPipeline.Chain chain,
                                 String notice) {
        return askOrDeny(context, chain, notice, false, null);
    }

    private ToolOutput askOrDeny(ToolExecutionPipeline.Context context,
                                 ToolExecutionPipeline.Chain chain,
                                 String notice, boolean suggestCommandPrefix,
                                 SwitchableHitlHandler.TaskCommand taskCommand) {
        String denial = currentPermissionMode().denyReason();
        boolean canAsk = hitlHandler != null && hitlHandler.isEnabled();
        if (denial.isEmpty() && canAsk) {
            return executeAfterExplicitApproval(context, chain, notice, suggestCommandPrefix, taskCommand);
        }
        String reason = denial.isEmpty()
                ? "当前没有可用的审批通道（HITL 关闭），未获授权的动作不能放行"
                : denial;
        if (notice != null && !notice.isBlank()) {
            reason += "。" + com.devcli.policy.SensitiveDataRedactor.redact(notice);
        }
        recordToolAudit(AuditLog.AuditEntry.denyByPolicy(
                context.name(), context.argumentsJson(), reason, 0L), context);
        return ToolOutput.rejected(ToolErrorCode.POLICY_DENIED, "[模式] 已拒绝：" + reason);
    }

    /**
     * 交给分类器的出口：{@code auto} 模式下由它判定，其余情况照常询问。
     *
     * <p>只接收规则、项目编辑和独立安全要求处理后仍未决的动作。</p>
     *
     * <p>与 {@link #askOrDeny} 分开是必要的：后者承载的是「有独立理由必须问」的动作——删除确认、
     * 命令删除、回滚确认、逐次审批。把它们一起交给分类器，等于让模型替用户取消
     * 这些刻意不可免除的硬要求。</p>
     */
    private ToolOutput askOrClassify(ToolExecutionPipeline.Context context,
                                     ToolExecutionPipeline.Chain chain,
                                     String hostApprovalReason,
                                     SwitchableHitlHandler.TaskCommand taskCommand) {
        PermissionClassifier classifier = permissionClassifier;
        if (currentPermissionMode().askPolicy() != PermissionMode.AskPolicy.AUTO) {
            return askOrDeny(context, chain, hostApprovalReason, true, taskCommand);
        }
        if (classifier == null) {
            return askOrDeny(context, chain, "权限分类器未装配，请确认本次操作。");
        }
        if (context.executionContext().remainingNanos() == 0) {
            return ToolOutput.timedOut("审批期限已到，未执行");
        }
        PermissionClassifier.Verdict verdict;
        try {
            verdict = classifier.classify(new PermissionClassifier.Request(
                    context.name(), context.argumentsJson(), getProjectPath(),
                    currentPermissionMode().id(), context.attribute("approval.trusted.intent", String.class), classifierRules(context.name())));
        } catch (java.io.IOException failure) {
            if (Thread.currentThread().isInterrupted() || context.executionContext().isCancelled()) {
                return ToolOutput.cancelled("权限分类已取消，未执行");
            }
            return askOrDeny(context, chain, "权限分类失败，请确认本次操作：" + failure.getMessage());
        }
        if (verdict.decision() == PermissionClassifier.Decision.ASK) {
            return askOrDeny(context, chain, "权限分类需要确认：" + verdict.reason(), false, taskCommand);
        }
        if (verdict.decision() == PermissionClassifier.Decision.DENY) {
            recordToolAudit(AuditLog.AuditEntry.denyByPolicy(context.name(), context.argumentsJson(),
                    "分类器阻止：" + verdict.reason(), 0L), context);
            return ToolOutput.rejected(ToolErrorCode.POLICY_DENIED,
                    "[分类器] 已阻止：" + verdict.reason());
        }
        context.putAttribute(PIPELINE_APPROVAL_SOURCE, "permission_classifier");
        if (hitlHandler != null) {
            hitlHandler.onTaskGrantAllow(context.name(), "分类器放行：" + verdict.reason());
        }
        return chain.proceed(context);
    }

    @Override
    protected ToolOutput reviewMemorySave(ToolExecutionPipeline.Context context) {
        PermissionEvaluator.Result rules = PermissionEvaluator.evaluate(
                "save_memory", ApprovalGate.resourceValues("save_memory",
                        parsedArgumentsOf(context), approvalPathScope), permissionRules);
        if (rules.outcome() == PermissionEvaluator.Outcome.HARD_DENY
                || !currentPermissionMode().denyReason().isEmpty()) {
            return ToolOutput.rejected(ToolErrorCode.POLICY_DENIED, "当前权限策略禁止保存长期记忆");
        }
        ApprovalResult answer = null;
        if (hitlHandler != null && hitlHandler.isEnabled()) {
            try {
                approvalLock.lockInterruptibly();
                try {
                    if (context.executionContext().isCancelled()) return ToolOutput.cancelled("记忆审批已取消");
                    if (context.executionContext().remainingNanos() == 0) return ToolOutput.timedOut("记忆审批已超时");
                    answer = hitlHandler.requestApproval(ApprovalRequest.of("save_memory",
                            context.argumentsJson(), null, context.invocationId(),
                            "user_request".equals(parsedArgumentsOf(context).path("intent").asText())
                                    ? "模型声明用户明确要求保存以下主题、作用域和内容，可能更新同名记忆；仅本次确认有效。"
                                    : "模型主动提出保存以下 project/feedback 经验，不覆盖已有主题；仅本次确认有效。"));
                } finally {
                    approvalLock.unlock();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ToolOutput.cancelled("记忆审批已取消");
            }
        }
        if (context.executionContext().isCancelled()) return ToolOutput.cancelled("记忆审批已取消");
        if (context.executionContext().remainingNanos() == 0) return ToolOutput.timedOut("记忆审批已超时");
        if (answer != null && answer.decision() == ApprovalResult.Decision.APPROVED) {
            context.putAttribute(PIPELINE_APPROVAL_SOURCE, "memory_once");
            return null;
        }
        recordToolAudit(AuditLog.AuditEntry.denyByHitl("save_memory", "{}",
                "未获得单次记忆写入确认", 0L), context);
        return ToolOutput.rejected(ToolErrorCode.HITL_REJECTED,
                "长期记忆写入仅接受单次确认；自动分类、全部批准或关闭审批均不能放行");
    }

    @Override
    protected com.devcli.policy.SensitiveContentPolicy.Decision reviewSensitiveContent(
            String tool, com.devcli.policy.SensitiveContentPolicy.Inspection inspection,
            String purpose, String target, boolean redactionAllowed) {
        if (!hitlHandler.isEnabled() || !currentPermissionMode().denyReason().isEmpty()) {
            return com.devcli.policy.SensitiveContentPolicy.Decision.REJECT;
        }
        ApprovalResult result;
        try {
            approvalLock.lockInterruptibly();
            try {
                result = hitlHandler.requestApproval(ApprovalRequest.content(tool,
                        inspection.typeLabels(), purpose, target, redactionAllowed, inspection.source()));
            } finally {
                approvalLock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return com.devcli.policy.SensitiveContentPolicy.Decision.REJECT;
        }
        if (result != null && result.decision() == ApprovalResult.Decision.APPROVED) {
            recordContentDecision(tool, inspection.typeLabels(), purpose, target, "allow_once");
            return com.devcli.policy.SensitiveContentPolicy.Decision.ALLOW_ONCE;
        }
        if (result != null && result.isRedacted() && redactionAllowed) {
            recordContentDecision(tool, inspection.typeLabels(), purpose, target, "redact");
            return com.devcli.policy.SensitiveContentPolicy.Decision.REDACT;
        }
        recordContentDecision(tool, inspection.typeLabels(), purpose, target, "reject");
        return com.devcli.policy.SensitiveContentPolicy.Decision.REJECT;
    }

    private ToolOutput executeAfterExplicitApproval(ToolExecutionPipeline.Context context,
                                                    ToolExecutionPipeline.Chain chain,
                                                    String sensitiveNotice, boolean suggestCommandPrefix,
                                                    SwitchableHitlHandler.TaskCommand taskCommand) {
        long start = System.nanoTime();
        String originalArguments = context.argumentsJson();
        String approvalId = context.invocationId() + "/approval";
        context.putAttribute(PIPELINE_APPROVAL_ID, approvalId);
        ApprovalRequest request = ApprovalRequest.of(
                context.name(), originalArguments, null, approvalId, sensitiveNotice);
        boolean definitionReview = mcpDefinitionNeedsApproval(context);
        if (definitionReview) request = ApprovalRequest.mcpDefinition(
                context.name(), originalArguments, approvalId, sensitiveNotice);
        boolean host = toolEffect(context.name()) == ToolEffect.HOST_PROCESS && commandExecutesOnHost()
                && context.attribute(GitReadOnlyCommand.PLAN_ATTRIBUTE, GitReadOnlyCommand.class) == null;
        if (host) {
            String rule = trustedProject() && suggestCommandPrefix
                    ? com.devcli.policy.CommandPermissionRules.suggestedRule(parsedArgumentsOf(context).path("command").asText()) : null;
            var display = ((com.fasterxml.jackson.databind.node.ObjectNode) parsedArgumentsOf(context)).deepCopy();
            var cwd = taskCommand == null ? resolveSafePath(display.path("cwd").asText(".")) : taskCommand.cwd();
            display.put("working_directory", cwd.toString());
            context.putAttribute("approval.cwd", cwd);
            request = ApprovalRequest.hostCommand(display.toString(), approvalId, sensitiveNotice, rule,
                    taskCommand != null);
        }
        boolean incompleteIntent = Boolean.TRUE.equals(context.attribute("approval.intent.incomplete", Boolean.class));
        if (incompleteIntent && !host) {
            request = new ApprovalRequest(request.toolName(), request.arguments(), request.dangerLevel(),
                    request.riskDescription(), request.suggestion(), request.callerContext(),
                    sensitiveNotice, true, false);
        }
        ApprovalResult result;
        try {
            approvalLock.lockInterruptibly();
            try {
                if (context.executionContext().isCancelled()) return ToolOutput.cancelled("审批已取消，未执行");
                if (context.executionContext().remainingNanos() == 0) return ToolOutput.timedOut("审批期限已到，未执行");
                result = hitlHandler.requestApproval(request);
            } finally {
                approvalLock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolOutput.cancelled("等待人工审批时执行被取消");
        }

        if (context.executionContext().isCancelled()) return ToolOutput.cancelled("审批期间已取消，未执行");
        if (context.executionContext().remainingNanos() == 0) return ToolOutput.timedOut("审批期间期限已到，未执行");

        boolean approvedExactCommand = taskCommand != null && result != null && result.isApprovedAll();
        if (result == null || result.isRedacted()
                || (host && result.decision() != ApprovalResult.Decision.APPROVED
                && result.decision() != ApprovalResult.Decision.APPROVED_PREFIX
                && !approvedExactCommand
                && !result.isRejected())
                || (incompleteIntent && result.isApproved()
                && result.decision() != ApprovalResult.Decision.APPROVED && !approvedExactCommand)
                || (definitionReview && result.isApproved()
                && result.decision() != ApprovalResult.Decision.APPROVED)) {
            return ToolOutput.rejected(ToolErrorCode.HITL_REJECTED,
                    "当前审批不支持此决策，未执行");
        }
        if (result.decision() == ApprovalResult.Decision.APPROVED_PREFIX) {
            if (request.commandAllowRule() == null) return ToolOutput.rejected(ToolErrorCode.HITL_REJECTED, "当前操作不能保存命令前缀");
            try {
                projectPermissions.allow(permissionProject, request.commandAllowRule());
            } catch (java.io.IOException failure) {
                return ToolOutput.error(ToolErrorCode.EXECUTION_FAILED, "命令规则保存失败，未执行：" + failure.getMessage(), false);
            }
        }
        if (result.isRejected()) {
            String reason = result.reason() != null && !result.reason().isBlank()
                    ? result.reason()
                    : "用户拒绝了此操作";
            recordToolAudit(AuditLog.AuditEntry.denyByHitl(
                    context.name(), originalArguments, reason, elapsedMillis(start)), context);
            return ToolOutput.rejected(ToolErrorCode.HITL_REJECTED,
                    "[HITL] 操作已被拒绝：" + reason);
        }

        if (result.isSkipped()) {
            recordToolAudit(AuditLog.AuditEntry.denyByHitl(
                    context.name(), originalArguments, "用户跳过", elapsedMillis(start)), context);
            return ToolOutput.rejected(ToolErrorCode.HITL_REJECTED,
                    "[HITL] 操作已被跳过");
        }

        context.putAttribute(PIPELINE_APPROVAL_ID, approvalId);
        context.putAttribute(PIPELINE_APPROVAL_SOURCE, AuditLog.APPROVER_HITL);
        if (definitionReview) acknowledgeMcpDefinition(context);
        ToolOutput output = chain.proceed(context);
        if (approvedExactCommand && output.isSuccess()) {
            ((SwitchableHitlHandler) hitlHandler).approveInTask(taskCommand, approvalId);
        }
        return output;
    }

    private static long elapsedMillis(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    @Override
    protected ToolRegistry createProjectForkRegistry(ResourceLeaseMaintenance maintenance) {
        return new HitlToolRegistry(hitlHandler, maintenance, approvalLock, permissionMode)
                .inheritProjectPermissions(this)
                .withPermissionRules(permissionRules)
                .withPermissionClassifier(permissionClassifier)
                // 同步 fork 共享本任务的用户原文，后台 fork 在派发时冻结。
                .withTrustedIntentContext(trustedIntentContext);
    }

    private HitlToolRegistry inheritProjectPermissions(HitlToolRegistry parent) {
        projectPermissions = parent.projectPermissions;
        permissionProject = parent.permissionProject;
        permissionRoot = parent.permissionRoot;
        return this;
    }

    public HitlHandler getHitlHandler() {
        return hitlHandler;
    }
}
