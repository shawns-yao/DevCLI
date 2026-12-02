package com.devcli.runtime.api;

import com.devcli.agent.AgentTurnInbox;
import com.devcli.llm.LlmClient;
import com.devcli.memory.CompactBoundaryMetadata;
import com.devcli.runtime.AgentSessionRuntime;
import com.devcli.event.RunEventSink;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Runtime API 的持久会话执行器：每个 thread 绑定一个 AgentSessionRuntime，
 * 队列、历史、取消和工具资源不再在每个 HTTP turn 中重新创建。
 */
public final class RuntimeSessionTurnRunner implements TurnRunner, AutoCloseable {
    private final LlmClient llmClient;
    private final RuntimeThreadStore store;
    private final Path projectPath;
    private final int checkpointTriggerTokens;
    private final Supplier<LlmClient> memoryCuratorClientSupplier;
    private record SessionKey(String threadId, String branchId) {}
    private final ConcurrentHashMap<SessionKey, AgentSessionRuntime> sessions = new ConcurrentHashMap<>();

    public RuntimeSessionTurnRunner(LlmClient llmClient, RuntimeThreadStore store, Path projectPath) {
        this(llmClient, store, projectPath, RuntimeCheckpointPolicy.configuredTriggerTokens(), () -> null);
    }

    public RuntimeSessionTurnRunner(LlmClient llmClient, RuntimeThreadStore store, Path projectPath,
                                    Supplier<LlmClient> memoryCuratorClientSupplier) {
        this(llmClient, store, projectPath, RuntimeCheckpointPolicy.configuredTriggerTokens(),
                memoryCuratorClientSupplier);
    }

    public RuntimeSessionTurnRunner(LlmClient llmClient, RuntimeThreadStore store,
                                    Path projectPath, int checkpointTriggerTokens) {
        this(llmClient, store, projectPath, checkpointTriggerTokens, () -> null);
    }

    private RuntimeSessionTurnRunner(LlmClient llmClient, RuntimeThreadStore store,
                                     Path projectPath, int checkpointTriggerTokens,
                                     Supplier<LlmClient> memoryCuratorClientSupplier) {
        this.llmClient = java.util.Objects.requireNonNull(llmClient, "llmClient");
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.projectPath = java.util.Objects.requireNonNull(projectPath, "projectPath")
                .toAbsolutePath().normalize();
        this.checkpointTriggerTokens = Math.max(0, checkpointTriggerTokens);
        this.memoryCuratorClientSupplier = memoryCuratorClientSupplier == null ? () -> null
                : memoryCuratorClientSupplier;
    }

    @Override
    public Path projectPath() {
        return projectPath;
    }

    @Override
    public TurnResult run(String threadId, String input, RunEventSink eventSink) {
        AgentSessionRuntime session = session(threadId);
        session.agent().setCompactionSourceCursorSupplier(() -> store.compactionSourceCursor(threadId));
        session.agent().setCompactionContextSupplier(
                () -> store.compactionContext(threadId, projectPath.toString()));
        session.agent().setOriginalHistorySupplier(() -> store.originalConversationMessages(threadId));
        session.setRunEventSink(eventSink);
        eventSink.emit(new com.devcli.event.RunEvent.SessionStateChanged(
                threadId, "running", "turn_started"));
        List<LlmClient.Message> before = session.agent().getConversationHistory();
        try {
            AgentSessionRuntime.RunResult result = session.runBlocking(input);
            boolean compacted = checkpointTriggerTokens > 0
                    && session.agent().compactHistoryForPersistence(checkpointTriggerTokens);
            List<LlmClient.Message> history = session.agent().getConversationHistory();
            compacted |= hasNewCompactionBoundary(before, history);
            if (compacted) {
                emitCompactionBoundary(history, eventSink);
            }
            TurnRunner.CheckpointCandidate checkpoint = RuntimeCheckpointCandidateFactory
                    .fromHistory(history, compacted)
                    .orElse(null);
            String output = result.output().isBlank() ? latestAssistantContent(history) : result.output();
            return new TurnResult(output, checkpoint);
        } finally {
            synchronized (store) {
                if (!store.isClosed()) store.saveQueueSnapshot(threadId, session.inbox().snapshot());
            }
            eventSink.emit(new com.devcli.event.RunEvent.SessionStateChanged(
                    threadId, "idle", "turn_finished"));
        }
    }

    @Override
    public QueueResult enqueueSteering(String threadId, String input) {
        return enqueue(threadId, input, AgentTurnInbox.Channel.STEERING);
    }

    @Override
    public QueueResult enqueueFollowUp(String threadId, String input) {
        return enqueue(threadId, input, AgentTurnInbox.Channel.FOLLOW_UP);
    }

    @Override
    public QueueResult clearQueue(String threadId) {
        synchronized (store) {
            AgentSessionRuntime session = session(threadId);
            session.inbox().clear();
            store.saveQueueSnapshot(threadId, session.inbox().snapshot());
        }
        return new QueueResult(true, AgentTurnInbox.Channel.FOLLOW_UP,
                "cleared", 0, 0);
    }

    @Override
    public boolean cancelCurrent(String threadId) {
        AgentSessionRuntime session = session(threadId);
        boolean running = session.isRunning();
        session.abort();
        return running;
    }

    private QueueResult enqueue(String threadId, String input, AgentTurnInbox.Channel channel) {
        synchronized (store) {
            AgentSessionRuntime session = session(threadId);
            AgentTurnInbox.EnqueueResult result = channel == AgentTurnInbox.Channel.STEERING
                    ? session.inbox().enqueueSteering(input)
                    : session.inbox().enqueueFollowUp(input);
            if (result.accepted()) {
                store.saveQueueSnapshot(threadId, session.inbox().snapshot());
            }
            return QueueResult.from(result, channel);
        }
    }

    private AgentSessionRuntime session(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            throw new IllegalArgumentException("threadId is required");
        }
        synchronized (store) {
            SessionKey key = new SessionKey(threadId, store.executionBranchId(threadId));
            return sessions.computeIfAbsent(key, ignored -> restoreSession(threadId));
        }
    }

    private AgentSessionRuntime restoreSession(String threadId) {
        AgentSessionRuntime session = AgentSessionRuntime.create(
                llmClient, memoryCuratorClientSupplier.get(), projectPath, RunEventSink.NO_OP);
        RuntimeThreadStore.ContextView view = store.contextView(threadId);
        session.agent().restoreConversation(view.conversationEvents(), view.messages());
        view.userInputs().forEach(session.agent()::recordUserIntent);
        if (!view.messages().isEmpty()) session.agent().markTrustedIntentIncomplete();
        AgentTurnInbox.Snapshot queued = store.queueSnapshot(threadId);
        queued.steering().forEach(item -> session.inbox().enqueueSteering(item.text()));
        queued.followUp().forEach(item -> session.inbox().enqueueFollowUp(item.text()));
        return session;
    }

    private static boolean hasNewCompactionBoundary(List<LlmClient.Message> before,
                                                     List<LlmClient.Message> after) {
        return !latestCompactionBoundary(before).equals(latestCompactionBoundary(after));
    }

    private static String latestCompactionBoundary(List<LlmClient.Message> messages) {
        String latest = "";
        if (messages == null) return latest;
        for (LlmClient.Message message : messages) {
            if (message != null && CompactBoundaryMetadata
                    .parseFromSummaryMessage(message.content()).isPresent()) {
                latest = message.content();
            }
        }
        return latest;
    }

    private static void emitCompactionBoundary(List<LlmClient.Message> history,
                                               RunEventSink eventSink) {
        String boundary = latestCompactionBoundary(history);
        CompactBoundaryMetadata.parseFromSummaryMessage(boundary).ifPresent(metadata -> {
            if (metadata.sourceEventEnd() > 0) {
                eventSink.emit(new com.devcli.event.RunEvent.ContextCompacted(
                        metadata.sourceEventStart(),
                        metadata.sourceEventEnd(),
                        metadata.sourceHash(),
                        metadata.projectionHash(),
                        metadata.mode()));
            }
        });
    }

    private static String latestAssistantContent(List<LlmClient.Message> history) {
        if (history == null) return "";
        for (int index = history.size() - 1; index >= 0; index--) {
            LlmClient.Message message = history.get(index);
            if (message != null && "assistant".equals(message.role())
                    && message.content() != null && !message.content().isBlank()) {
                return message.content();
            }
        }
        return "";
    }

    @Override
    public void close() {
        sessions.values().forEach(AgentSessionRuntime::close);
        sessions.clear();
    }
}
