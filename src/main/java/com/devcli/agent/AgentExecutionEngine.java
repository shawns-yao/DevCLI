package com.devcli.agent;

import com.devcli.tool.ToolContract;
import com.devcli.hook.HookDispatcher;
import com.devcli.hook.HookLifecycle;
import com.devcli.context.TokenUsageFormatter;
import com.devcli.llm.LlmClient;
import com.devcli.llm.SamplingRequestCoordinator;
import com.devcli.concurrent.CancellationContext;
import com.devcli.concurrent.RunContext;
import com.devcli.event.RunEvent;
import com.devcli.event.RunEventSink;
import com.devcli.event.RunEventStreamListener;
import com.devcli.tool.ToolRegistry;
import com.devcli.tool.ToolPresentation;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * ReAct、Plan task 和 SubAgent 共用的单轮 LLM/工具循环。
 */
final class AgentExecutionEngine<R> {
    static final class ToolTerminationUnconfirmed extends IOException {
        ToolTerminationUnconfirmed(String message) {
            super(message);
        }
    }

    interface Delegate<R> {
        com.devcli.event.ConversationJournal history();

        List<LlmClient.Tool> toolDefinitions(int iteration);

        /** 当前轮模型可见定义与执行绑定的不可变快照；旧委托可返回 null 保持兼容。 */
        default ToolContract.ToolSnapshot toolSnapshot(int iteration) {
            return null;
        }

        LlmClient.StreamListener streamListener();

        default RunEventSink eventSink() {
            return RunEventSink.NO_OP;
        }

        default LlmClient.ToolChoice toolChoice(int iteration) {
            return LlmClient.ToolChoice.AUTO;
        }

        default ToolPresentation toolPresentation(String toolName) {
            return ToolPresentation.defaultFor(toolName);
        }

        default int maxIterations() {
            return Integer.MAX_VALUE;
        }

        default boolean isCancelled() {
            return CancellationContext.isCancelled();
        }

        default List<AgentTurnInbox.Item> drainSteeringMessages() {
            return List.of();
        }

        default List<AgentTurnInbox.Item> drainFollowUpMessages() {
            return List.of();
        }

        default void queuedMessagesDelivered(AgentTurnInbox.Channel channel,
                                             List<AgentTurnInbox.Item> messages) {
        }

        void beforeIteration(int iteration, AgentBudget budget);

        default void afterResponse(LlmClient.ChatResponse response, int iteration, AgentBudget budget) {
        }

        default LlmClient.ChatResponse normalizeResponse(
                LlmClient.ChatResponse response, int iteration, AgentBudget budget) {
            return response;
        }

        default String retryInstructionAfterResponseWithoutTools(
                LlmClient.ChatResponse response, int iteration, AgentBudget budget) {
            return "";
        }

        default void beforeToolExecution(LlmClient.ChatResponse response, int iteration,
                                         AgentBudget budget) {
        }

        List<ToolContract.ToolExecutionResult> executeTools(List<LlmClient.ToolCall> toolCalls,
                                                            int iteration);

        /** 使用与模型请求相同的工具快照执行当前轮调用。 */
        default List<ToolContract.ToolExecutionResult> executeTools(
                List<LlmClient.ToolCall> toolCalls,
                int iteration,
                ToolContract.ToolSnapshot snapshot) {
            return executeTools(toolCalls, iteration);
        }

        default void afterToolResults(LlmClient.ChatResponse response,
                                      List<ToolContract.ToolExecutionResult> toolResults,
                                      int iteration,
                                      AgentBudget budget) {
        }

        /** 返回工具证据触发的确定性内部纠偏指令；空串表示无需追加。 */
        default String instructionAfterToolResults(
                LlmClient.ChatResponse response,
                List<ToolContract.ToolExecutionResult> toolResults,
                int iteration,
                AgentBudget budget) {
            return "";
        }

        /** 自动刷新过期上下文；key 为项目相对路径，value 为当前真实内容。 */
        default Map<String, String> refreshStaleContext() {
            return Map.of();
        }

        default String contextScope() {
            return "";
        }

        default Optional<R> completedAfterToolResults(
                LlmClient.ChatResponse response,
                List<ToolContract.ToolExecutionResult> toolResults,
                int iteration,
                AgentBudget budget) {
            return Optional.empty();
        }

        R completed(LlmClient.ChatResponse response, AgentBudget budget);

        R cancelled(AgentBudget budget);

        R budgetExceeded(AgentBudget.ExitReason reason, AgentBudget budget);

        R iterationLimitReached(AgentBudget budget);

        R failed(IOException error, AgentBudget budget);
    }

    private final LlmClient llmClient;
    private final AgentBudget budget;
    private final HookLifecycle hookLifecycle;
    private final SamplingRequestCoordinator samplingRequests;
    private final RepeatToolAdvisor repeatToolAdvisor;
    private final ContextReferenceGuard.ReferenceRegistry contextReferenceRegistry;
    private final String engineId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);

    AgentExecutionEngine(LlmClient llmClient, AgentBudget budget) {
        this(llmClient, budget, null, SamplingRequestCoordinator.shared());
    }

    AgentExecutionEngine(LlmClient llmClient, AgentBudget budget, HookLifecycle hookLifecycle) {
        this(llmClient, budget, hookLifecycle, SamplingRequestCoordinator.shared());
    }

    AgentExecutionEngine(LlmClient llmClient, AgentBudget budget, HookLifecycle hookLifecycle,
                         SamplingRequestCoordinator samplingRequests) {
        this(llmClient, budget, hookLifecycle, samplingRequests,
                new ContextReferenceGuard.ReferenceRegistry());
    }

    AgentExecutionEngine(LlmClient llmClient, AgentBudget budget, HookLifecycle hookLifecycle,
                         ContextReferenceGuard.ReferenceRegistry contextReferenceRegistry) {
        this(llmClient, budget, hookLifecycle, SamplingRequestCoordinator.shared(), contextReferenceRegistry);
    }

    AgentExecutionEngine(LlmClient llmClient, AgentBudget budget, HookLifecycle hookLifecycle,
                         SamplingRequestCoordinator samplingRequests,
                         ContextReferenceGuard.ReferenceRegistry contextReferenceRegistry) {
        this.llmClient = Objects.requireNonNull(llmClient, "llmClient");
        this.budget = Objects.requireNonNull(budget, "budget");
        this.hookLifecycle = hookLifecycle;
        this.samplingRequests = Objects.requireNonNull(samplingRequests, "samplingRequests");
        this.contextReferenceRegistry = Objects.requireNonNullElseGet(
                contextReferenceRegistry, ContextReferenceGuard.ReferenceRegistry::new);
        this.repeatToolAdvisor = RepeatToolAdvisor.fromSystemProperties();
    }

    R run(Delegate<R> delegate) {
        return ToolRegistry.runWithToolTask(UUID.randomUUID().toString(),
                () -> ToolRegistry.runWithResultEvents(delegate.eventSink(), () -> {
                    try (var recording = delegate.history().recordTo(delegate.eventSink())) {
                        return runInToolTask(delegate);
                    }
                }));
    }

    private R runInToolTask(Delegate<R> delegate) {
        Objects.requireNonNull(delegate, "delegate");
        if (hookLifecycle == null || hookLifecycle.isEmpty()) {
            return runLoop(delegate);
        }
        R result = null;
        HookDispatcher.HookExecutionException hookFailure = null;
        Throwable primaryFailure = null;
        try {
            hookLifecycle.bindEventSink(delegate.eventSink());
            hookLifecycle.startAgent();
            result = runLoop(delegate);
        } catch (HookDispatcher.HookExecutionException e) {
            hookFailure = e;
        } catch (RuntimeException | Error e) {
            primaryFailure = e;
        }
        try {
            hookLifecycle.endAgent();
        } catch (HookDispatcher.HookExecutionException e) {
            if (hookFailure == null) {
                hookFailure = e;
            } else {
                hookFailure.addSuppressed(e);
            }
        }
        if (primaryFailure instanceof RuntimeException runtimeException) {
            if (hookFailure != null) runtimeException.addSuppressed(hookFailure);
            throw runtimeException;
        }
        if (primaryFailure instanceof Error error) {
            if (hookFailure != null) error.addSuppressed(hookFailure);
            throw error;
        }
        if (hookFailure != null) {
            return delegate.failed(new IOException(hookFailure.getMessage(), hookFailure), budget);
        }
        return result;
    }

    private R runLoop(Delegate<R> delegate) {
        var images = new ImageContextManager(llmClient, new com.devcli.image.ImageArtifactStore());
        List<LlmClient.Tool> frozenDefinitions = null;
        boolean definitionsCaptured = false;
        ToolCallGovernance toolGovernance = new ToolCallGovernance();
        ContextReferenceGuard contextReferenceGuard = ContextReferenceGuard.fromHistory(
                delegate.history().messages(), contextReferenceRegistry);
        while (true) {
            RunEventSink eventSink = RunEventSink.composite(
                    delegate.eventSink(),
                    RunEventSink.fromStreamListener(delegate.streamListener()));
            if (delegate.isCancelled()) {
                emitState(eventSink, RunEvent.ExecutionState.CANCELLED,
                        budget.iteration(), "运行已取消");
                return delegate.cancelled(budget);
            }
            if (budget.iteration() >= delegate.maxIterations()) {
                FailureFeedback feedback = FailureFeedback.forBudget(
                        AgentBudget.ExitReason.HARD_ITERATION_LIMIT, budget);
                emitState(eventSink, RunEvent.ExecutionState.ITERATION_LIMIT_REACHED,
                        budget.iteration(), feedback.toRunEvent().reason());
                eventSink.emit(feedback.toRunEvent());
                return delegate.iterationLimitReached(budget);
            }
            AgentBudget.ExitReason exitReason = budget.check();
            if (exitReason != AgentBudget.ExitReason.WITHIN_BUDGET) {
                String reason = budget.describeExit(exitReason);
                emitState(eventSink, RunEvent.ExecutionState.BUDGET_EXCEEDED,
                        budget.iteration(), reason);
                emitCircuitBreaker(eventSink, exitReason, reason);
                eventSink.emit(FailureFeedback.forBudget(exitReason, budget).toRunEvent());
                return delegate.budgetExceeded(exitReason, budget);
            }

            int iteration = budget.tryBeginIteration();
            if (iteration == 0) continue;
            if (hookLifecycle != null) {
                hookLifecycle.startTurn(iteration);
            }
            try {
                if (!images.prepare(delegate.history(), budget, eventSink)) continue;
            } catch (IOException error) {
                emitState(eventSink, RunEvent.ExecutionState.FAILED, iteration, error.getMessage());
                eventSink.emit(FailureFeedback.fromReason(error.getMessage()).toRunEvent());
                return delegate.failed(error, budget);
            }
            delegate.beforeIteration(iteration, budget);
            // 准备期间可能耗尽模型预算。已预留的轮数不重复检查。
            if (delegate.isCancelled() || !budget.hasModelBudget()) {
                continue;
            }

            RunEventStreamListener streamListener = new RunEventStreamListener(eventSink);
            try {
                emitState(eventSink, RunEvent.ExecutionState.THINKING,
                        iteration, "正在请求模型生成下一步动作");
                LlmClient.ChatResponse response;
                ToolContract.ToolSnapshot toolSnapshot;
                try (SamplingRequestCoordinator.RequestScope ignored =
                             samplingRequests.begin(samplingRequestId(iteration))) {
                    LlmClient.ToolChoice requestedToolChoice = delegate.toolChoice(iteration);
                    toolSnapshot = delegate.toolSnapshot(iteration);
                    List<LlmClient.Tool> originalDefinitions = toolSnapshot == null
                            ? delegate.toolDefinitions(iteration)
                            : toolSnapshot.definitions();
                    if (!definitionsCaptured) {
                        frozenDefinitions = originalDefinitions;
                        definitionsCaptured = true;
                    }
                    List<LlmClient.Tool> toolDefinitions = frozenDefinitions;
                    List<LlmClient.Message> requestMessages = com.devcli.llm.ToolResultContext.render(
                            delegate.history().messages());
                    eventSink.emit(RunEvent.ModelContext.from(
                            iteration, requestMessages, toolDefinitions == null ? List.of() : toolDefinitions));
                    if (frozenDefinitions != null && !frozenDefinitions.isEmpty()
                            && (originalDefinitions == null || originalDefinitions.isEmpty())) {
                        // 显式的无工具收尾通过 tool_choice 表达，定义前缀继续保持原样。
                        requestedToolChoice = LlmClient.ToolChoice.NONE;
                    }
                    if (toolSnapshot != null && toolSnapshot.definitions() != toolDefinitions) {
                        toolSnapshot = toolSnapshot.withDefinitions(toolDefinitions);
                    }
                    requestedToolChoice = contextReferenceGuard.toolChoice(requestedToolChoice);
                    response = llmClient.chat(
                            requestMessages,
                            toolDefinitions,
                            streamListener,
                            requestedToolChoice);
                }
                if (delegate.isCancelled()) {
                    salvagePartialAssistant(delegate, eventSink, streamListener, response);
                    emitState(eventSink, RunEvent.ExecutionState.CANCELLED,
                            iteration, "模型响应后检测到运行取消");
                    return delegate.cancelled(budget);
                }

                budget.recordTokens(
                        response.inputTokens(),
                        response.outputTokens(),
                        response.cachedInputTokens());
                eventSink.emit(new RunEvent.ModelUsage(
                        response.inputTokens(),
                        response.outputTokens(),
                        response.cachedInputTokens(),
                        TokenUsageFormatter.estimatedCostCnyValue(
                                llmClient,
                                response.inputTokens(),
                                response.outputTokens(),
                                response.cachedInputTokens())));
                delegate.afterResponse(response, iteration, budget);
                response = Objects.requireNonNullElse(
                        delegate.normalizeResponse(response, iteration, budget), response);
                if (hookLifecycle != null) {
                    hookLifecycle.assistantMessageCompleted(
                            iteration,
                            response.toolCalls() == null ? 0 : response.toolCalls().size());
                }

                if (response.hasToolCalls()) {
                    budget.recordToolCalls(response.toolCalls());
                    LlmClient.Message assistantMessage = LlmClient.Message.assistant(
                            response.reasoningContent(),
                            response.content(),
                            response.toolCalls());

                    delegate.history().add(assistantMessage);
                    delegate.beforeToolExecution(response, iteration, budget);
                    eventSink.emit(RunEvent.ToolCalls.from(
                            response.toolCalls(), delegate::toolPresentation));
                    boolean timeExpired = budget.wallClockExpired();
                    boolean admitted = !timeExpired && budget.reserveToolCalls(response.toolCalls());
                    if (admitted) {
                        if (hookLifecycle != null) {
                            hookLifecycle.toolExecutionsStarted(iteration, response.toolCalls());
                        }
                        emitState(eventSink, RunEvent.ExecutionState.TOOL_EXECUTING,
                                iteration, response.toolCalls().size() + " 个工具调用开始执行");
                    }
                    List<ToolContract.ToolExecutionResult> returnedResults = admitted
                            ? delegate.executeTools(response.toolCalls(), iteration, toolSnapshot)
                            : response.toolCalls().stream().map(call -> new ToolContract.ToolExecutionResult(
                                    call.id(), call.function().name(), call.function().arguments(),
                                    budget.describeExit(timeExpired ? AgentBudget.ExitReason.WALL_CLOCK_BUDGET_EXCEEDED
                                            : AgentBudget.ExitReason.TOOL_CALL_LIMIT), 0,
                                    com.devcli.tool.ToolStatus.REJECTED,
                                    com.devcli.tool.ToolErrorCode.TOOL_BUDGET_EXCEEDED, false, List.of())).toList();
                    ToolResultReconciler.Reconciliation reconciliation =
                            ToolResultReconciler.reconcile(
                                    response.toolCalls(), returnedResults, delegate::toolPresentation);
                    eventSink.emit(RunEvent.ToolResults.from(reconciliation.results()));
                    List<ToolContract.ToolExecutionResult> toolResults = ToolResultWindow.fit(
                            reconciliation.results(), ToolResultWindow.available(llmClient, delegate.history().messages(),
                                    toolSnapshot == null ? delegate.toolDefinitions(iteration) : toolSnapshot.definitions()));
                    emitPairingIssues(eventSink, reconciliation.issues());
                    emitState(eventSink, RunEvent.ExecutionState.TOOL_RESULTS_PAIRED,
                            iteration, toolResults.size() + " 个工具结果已按原调用顺序对账");
                    for (ToolContract.ToolExecutionResult toolResult : toolResults) {
                        budget.recordToolResult(toolResult);
                        LlmClient.Message toolMessage = LlmClient.Message.tool(
                                toolResult.id(), toolResult.result());

                        delegate.history().add(toolMessage);
                    }
                    budget.recordToolCycle(toolGovernance.observe(toolResults, toolSnapshot));
                    Optional<ToolContract.ToolExecutionResult> unconfirmed = reconciliation.results().stream()
                            .filter(result -> result.status() == com.devcli.tool.ToolStatus.TERMINATION_UNCONFIRMED)
                            .findFirst();
                    if (unconfirmed.isPresent()) {
                        delegate.afterToolResults(response, toolResults, iteration, budget);
                        String reason = "工具 " + unconfirmed.get().name() + " 的执行尚未确认终止";
                        emitState(eventSink, RunEvent.ExecutionState.FAILED, iteration, reason);
                        eventSink.emit(new RunEvent.FailureGuidance(
                                "TERMINATION_UNCONFIRMED", reason, "确认工具停止后，检查已经发生的副作用",
                                List.of(new RunEvent.FailureAction("MANUAL_TAKEOVER", "人工接手",
                                        "确认工具停止，再检查工作区与外部系统状态"))));
                        return delegate.failed(new ToolTerminationUnconfirmed(reason), budget);
                    }
                    if (hookLifecycle != null) {
                        if (admitted) {
                            hookLifecycle.toolResultsReceived(iteration, toolResults);
                        } else {
                            hookLifecycle.endTurn(iteration);
                        }
                    }
                    delegate.afterToolResults(response, toolResults, iteration, budget);
                    String refreshInstruction = refreshStaleContext(
                            delegate, eventSink, toolResults, iteration);
                    String toolResultInstruction = combineRetryInstructions(refreshInstruction,
                            delegate.instructionAfterToolResults(
                                    response, toolResults, iteration, budget));
                    if (toolResultInstruction != null && !toolResultInstruction.isBlank()) {
                        LlmClient.Message instructionMessage =
                                LlmClient.Message.internalUser(toolResultInstruction.trim());

                        delegate.history().add(instructionMessage);
                    }
                    contextReferenceGuard.observe(toolResults);
                    String referenceFailure = contextReferenceGuard.terminalFailure();
                    if (!referenceFailure.isBlank()) {
                        emitState(eventSink, RunEvent.ExecutionState.FAILED, iteration, referenceFailure);
                        eventSink.emit(FailureFeedback.fromReason(referenceFailure).toRunEvent());
                        return delegate.failed(new IOException(referenceFailure), budget);
                    }
                    Optional<R> completed = admitted && contextReferenceGuard.isSatisfied()
                            ? delegate.completedAfterToolResults(response, toolResults, iteration, budget)
                            : Optional.empty();
                    if (completed.isPresent()) {
                        emitState(eventSink, RunEvent.ExecutionState.COMPLETED,
                                iteration, "工具结果满足当前执行入口的完成条件");
                        return completed.get();
                    }
                    deliverQueuedMessages(delegate, eventSink, AgentTurnInbox.Channel.STEERING,
                            delegate.drainSteeringMessages());
                    injectRepeatToolReminders(delegate, eventSink, toolResults);
                    continue;
                }

                String retryInstruction = combineRetryInstructions(
                        contextReferenceGuard.retryInstruction(),
                        delegate.retryInstructionAfterResponseWithoutTools(response, iteration, budget));
                if (retryInstruction != null && !retryInstruction.isBlank()) {
                    LlmClient.Message assistantMessage = LlmClient.Message.assistant(
                            response.reasoningContent(), response.content());
                    LlmClient.Message retryMessage = LlmClient.Message.internalUser(retryInstruction);
                    delegate.history().add(assistantMessage);
                    delegate.history().add(retryMessage);
                    continue;
                }

                LlmClient.Message assistantMessage = LlmClient.Message.assistant(
                        response.reasoningContent(), response.content());

                delegate.history().add(assistantMessage);
                if (deliverQueuedMessages(delegate, eventSink, AgentTurnInbox.Channel.STEERING,
                        delegate.drainSteeringMessages())) {
                    continue;
                }
                if (deliverQueuedMessages(delegate, eventSink, AgentTurnInbox.Channel.FOLLOW_UP,
                        delegate.drainFollowUpMessages())) {
                    continue;
                }
                emitState(eventSink, RunEvent.ExecutionState.COMPLETED,
                        iteration, "模型返回最终答复");
                return delegate.completed(response, budget);
            } catch (IOException e) {
                salvagePartialAssistant(delegate, eventSink, streamListener, null);
                emitState(eventSink, RunEvent.ExecutionState.FAILED,
                        iteration, e.getMessage());
                eventSink.emit(FailureFeedback.fromReason(e.getMessage()).toRunEvent());
                return delegate.failed(e, budget);
            }
        }
    }

    /**
     * 中断挽救：把已经流出的 reasoning / content 写回历史。
     *
     * 不这么做，内容只在终端显示过、历史里不存在：下一轮重放或压缩后，用户会看到
     * 「刚才明明回答了一半，现在没了」。只补文本、不补工具调用——取消后不会再执行
     * 工具，留下没有配对结果的 tool_call 会让下一次请求违反消息协议。
     */
    private static <R> void salvagePartialAssistant(Delegate<R> delegate,
                                                    RunEventSink eventSink,
                                                    RunEventStreamListener streamListener,
                                                    LlmClient.ChatResponse response) {
        LlmClient.Message salvaged = streamListener.salvagedAssistantMessage();
        if (salvaged == null && response != null) {
            // 非流式响应下 listener 收不到 delta，退回完整响应文本。
            String visible = response.content();
            String think = response.reasoningContent();
            boolean hasVisible = visible != null && !visible.isBlank();
            boolean hasThink = think != null && !think.isBlank();
            if (hasVisible || hasThink) {
                salvaged = LlmClient.Message.assistant(hasThink ? think : "", hasVisible ? visible : "");
            }
        }
        if (salvaged == null) {
            return;
        }

        delegate.history().add(salvaged);
    }

    private static String combineRetryInstructions(String first, String second) {
        String left = first == null ? "" : first.trim();
        String right = second == null ? "" : second.trim();
        if (left.isEmpty()) {
            return right;
        }
        if (right.isEmpty()) {
            return left;
        }
        return left + "\n\n" + right;
    }

    private static <R> String refreshStaleContext(Delegate<R> delegate,
                                                   RunEventSink eventSink,
                                                   List<ToolContract.ToolExecutionResult> results,
                                                   int iteration) {
        boolean stale = results != null && results.stream().anyMatch(result ->
                result != null && result.errorCode() == com.devcli.tool.ToolErrorCode.STALE_CONTEXT);
        if (!stale) return "";
        String scope = delegate.contextScope();
        emitState(eventSink, RunEvent.ExecutionState.STALE_CONTEXT, iteration,
                "检测到写入依赖的上下文版本已失效");
        eventSink.emit(new RunEvent.ContextRefresh(scope,
                RunEvent.ContextRefreshState.STALE_CONTEXT, List.of(), "写闸门拒绝过期上下文"));
        emitState(eventSink, RunEvent.ExecutionState.REFRESHING_CONTEXT, iteration,
                "正在读取受影响资源的当前版本");
        eventSink.emit(new RunEvent.ContextRefresh(scope,
                RunEvent.ContextRefreshState.REFRESHING_CONTEXT, List.of(), "开始确定性刷新"));
        Map<String, String> refreshed = delegate.refreshStaleContext();
        if (refreshed == null || refreshed.isEmpty()) {
            emitState(eventSink, RunEvent.ExecutionState.FAILED_RETRYABLE, iteration,
                    "上下文刷新未取得受影响资源");
            eventSink.emit(new RunEvent.ContextRefresh(scope,
                    RunEvent.ContextRefreshState.FAILED_RETRYABLE, List.of(), "没有可刷新的资源"));
            return "上下文版本已失效，但自动刷新未取得资源。请重新调用 read_file 后再写入。";
        }
        List<String> resources = refreshed.keySet().stream().sorted().toList();
        eventSink.emit(new RunEvent.ContextRefresh(scope,
                RunEvent.ContextRefreshState.RUNNING, resources, "刷新完成，恢复执行"));
        StringBuilder instruction = new StringBuilder(
                "以下依赖资源已由执行管线自动刷新。必须丢弃基于旧版本生成的修改，"
                        + "根据这些当前内容重新生成，再调用写入工具：\n");
        for (String resource : resources) {
            instruction.append("\n<refreshed_file path=\"").append(resource).append("\">\n")
                    .append(refreshed.get(resource))
                    .append("\n</refreshed_file>\n");
        }
        return instruction.toString();
    }

    private String samplingRequestId(int iteration) {
        RunContext runContext = CancellationContext.currentRun();
        String runId = runContext == null ? "local" : runContext.runId();
        return runId + ":engine_" + engineId + ":iteration_" + iteration;
    }

    /**
     * 工具结果返回后观察连续重复调用：达到阈值时注入 advisory 提醒（不阻断、不改写），
     * 并暂缓停滞检测退出，把自我纠正机会留给提醒；超过最大阈值后停止暂缓，由
     * {@link AgentBudget} 的停滞检测作为最终兜底。
     */
    private void injectRepeatToolReminders(Delegate<R> delegate, RunEventSink eventSink,
                                           List<ToolContract.ToolExecutionResult> toolResults) {
        if (toolResults == null || toolResults.isEmpty()) {
            return;
        }
        List<RepeatToolAdvisor.Reminder> reminders = new ArrayList<>();
        for (ToolContract.ToolExecutionResult toolResult : toolResults) {
            RepeatToolAdvisor.Reminder reminder = repeatToolAdvisor.observeAndMaybeRemind(toolResult);
            if (reminder != null) {
                reminders.add(reminder);
            }
        }
        if (!reminders.isEmpty()) {
            String text = joinReminders(reminders);
            LlmClient.Message reminderMessage = LlmClient.Message.plugin(text);

            delegate.history().add(reminderMessage);
            RepeatToolAdvisor.Reminder first = reminders.get(0);
            eventSink.emit(new RunEvent.CustomMessage(
                    "repeat_tool_reminder",
                    text,
                    Map.of("tool", first.toolName(),
                            "consecutive", String.valueOf(first.consecutiveCount()),
                            "gentle", String.valueOf(first.gentle()),
                            "action", "ADVISORY")));
            eventSink.emit(new RunEvent.CustomMessage(
                    "tool_loop_guard",
                    text,
                    Map.of("tool", first.toolName(),
                            "consecutive", String.valueOf(first.consecutiveCount()),
                            "action", "ADVISORY")));
        }
        if (repeatToolAdvisor.suspendsStagnationExit()) {
            budget.resetStagnation();
        }
    }

    private static String joinReminders(List<RepeatToolAdvisor.Reminder> reminders) {
        StringBuilder sb = new StringBuilder();
        for (RepeatToolAdvisor.Reminder reminder : reminders) {
            if (!sb.isEmpty()) {
                sb.append("\n\n");
            }
            sb.append(reminder.text());
        }
        return sb.toString();
    }

    private void emitCircuitBreaker(RunEventSink eventSink,
                                    AgentBudget.ExitReason exitReason,
                                    String reason) {
        if (exitReason != AgentBudget.ExitReason.STAGNATION_DETECTED
                && exitReason != AgentBudget.ExitReason.REPEATED_TOOL_ERROR
                && exitReason != AgentBudget.ExitReason.TOOL_CYCLE_DETECTED
                && exitReason != AgentBudget.ExitReason.CONSECUTIVE_TOOL_FAILURES
                && exitReason != AgentBudget.ExitReason.TOOL_CALL_LIMIT) {
            return;
        }
        eventSink.emit(new RunEvent.CustomMessage(
                "tool_loop_guard",
                reason,
                Map.of("action", "CIRCUIT_BREAKER",
                        "reason", exitReason.name(),
                        "window", String.valueOf(budget.stagnationWindow()))));
    }

    private static void emitPairingIssues(
            RunEventSink eventSink, List<ToolResultReconciler.Issue> issues) {
        if (issues == null || issues.isEmpty()) {
            return;
        }
        String codes = issues.stream()
                .map(ToolResultReconciler.Issue::code)
                .distinct()
                .sorted()
                .reduce((left, right) -> left + "," + right)
                .orElse("");
        String content = issues.stream()
                .map(issue -> issue.code() + "[" + issue.toolCallId() + "]: " + issue.detail())
                .reduce((left, right) -> left + "; " + right)
                .orElse("");
        eventSink.emit(new RunEvent.CustomMessage(
                "tool_result_pairing_anomaly",
                content,
                Map.of("count", String.valueOf(issues.size()), "codes", codes)));
    }

    private static void emitState(RunEventSink eventSink,
                                  RunEvent.ExecutionState state,
                                  int iteration,
                                  String reason) {
        eventSink.emit(new RunEvent.ExecutionStateChanged(iteration, state, reason));
    }

    private boolean deliverQueuedMessages(Delegate<R> delegate,
                                          RunEventSink eventSink,
                                          AgentTurnInbox.Channel channel,
                                          List<AgentTurnInbox.Item> items) {
        if (items == null || items.isEmpty()) {
            return false;
        }
        for (AgentTurnInbox.Item item : items) {
            LlmClient.Message message = channel == AgentTurnInbox.Channel.STEERING
                    ? LlmClient.Message.steering(item.text())
                    : LlmClient.Message.followUp(item.text());

            delegate.history().add(message);
        }
        delegate.queuedMessagesDelivered(channel, List.copyOf(items));
        return true;
    }
}
