package com.devcli.runtime.api;

import com.devcli.agent.AgentTurnInbox;
import com.devcli.config.ConfigResolver;
import com.devcli.llm.LlmClient;
import com.devcli.memory.CompactBoundaryMetadata;
import com.devcli.memory.CompactBoundarySnapshot;
import com.devcli.memory.CompactBoundarySnapshotStore;
import com.devcli.memory.CompactionContext;
import com.devcli.memory.ContextProjectionBuilder;
import com.devcli.event.RunEvent;
import com.devcli.runtime.store.RunStore;
import com.devcli.concurrent.RecoveryEvidenceRef;
import com.devcli.runtime.store.SqliteRunStore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

public class RuntimeThreadStore implements RunStore {
    private static final Logger log = LoggerFactory.getLogger(RuntimeThreadStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    static final int SESSION_PROJECTION_VERSION = 1;
    static final int EVENT_FETCH_LIMIT = 128;

    private final Path dbPath;
    private final Connection connection;
    private final SqliteRunStore runStore;
    private boolean closed;

    /** 一次完整 turn 的输入/输出对，供后续 turn 重放历史上下文。 */
    public record TurnRecord(String input, String output, long completedEventId) {
        public TurnRecord(String input, String output) {
            this(input, output, 0);
        }
    }

    public record RuntimeCheckpoint(
            long id,
            String threadId,
            String branchId,
            long coveredThroughEventId,
            List<LlmClient.Message> messages,
            String summary,
            CompactBoundaryMetadata metadata,
            List<TurnRunner.MessageTreeNode> messageTree,
            Instant createdAt) {
        public RuntimeCheckpoint {
            messages = messages == null ? List.of() : List.copyOf(messages);
            summary = summary == null ? "" : summary;
            metadata = metadata == null ? new CompactBoundaryMetadata(
                    "unknown", "unknown", "unknown", 0, 0, 0, 0, 0, 0) : metadata;
            messageTree = messageTree == null ? List.of() : List.copyOf(messageTree);
        }
    }

    public record BranchRecord(String id, String threadId, String name,
                               String parentBranchId, long forkEventId,
                               boolean active, Instant createdAt) {
        public BranchRecord {
            id = id == null ? "" : id;
            threadId = threadId == null ? "" : threadId;
            name = name == null || name.isBlank() ? id : name;
            parentBranchId = parentBranchId == null ? "" : parentBranchId;
            createdAt = createdAt == null ? Instant.EPOCH : createdAt;
        }
    }

    public record ContextView(
            List<LlmClient.Message> messages,
            List<String> userInputs,
            List<RunEvent> conversationEvents,
            boolean trustedIntentIncomplete,
            long lastCompletedEventId,
            Optional<RuntimeCheckpoint> checkpoint) {
        public ContextView {
            messages = List.copyOf(messages);
            userInputs = List.copyOf(userInputs);
            conversationEvents = List.copyOf(conversationEvents);
            checkpoint = checkpoint == null ? Optional.empty() : checkpoint;
        }
    }

    public record SessionProjection(
            int projectionVersion,
            String logIdentity,
            long eventCursor,
            String title,
            String state,
            long inputTokens,
            long outputTokens,
            long cachedInputTokens,
            double estimatedCostCny,
            long toolCalls,
            long toolFailures,
            long hookCalls,
            long hookFailures) {
        public SessionProjection {
            logIdentity = logIdentity == null ? "" : logIdentity;
            title = title == null ? "" : title;
            state = state == null || state.isBlank() ? "idle" : state;
            eventCursor = Math.max(0, eventCursor);
            inputTokens = Math.max(0, inputTokens);
            outputTokens = Math.max(0, outputTokens);
            cachedInputTokens = Math.max(0, cachedInputTokens);
            estimatedCostCny = Math.max(0D, estimatedCostCny);
            toolCalls = Math.max(0, toolCalls);
            toolFailures = Math.max(0, toolFailures);
            hookCalls = Math.max(0, hookCalls);
            hookFailures = Math.max(0, hookFailures);
        }
    }

    public RuntimeThreadStore(Path dbPath) throws SQLException {
        this.dbPath = dbPath.toAbsolutePath().normalize();
        try {
            Path parent = this.dbPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (Exception e) {
            throw new SQLException("无法创建 Runtime API 数据库目录: " + e.getMessage(), e);
        }
        this.runStore = new SqliteRunStore(this.dbPath);
        try {
            this.connection = DriverManager.getConnection("jdbc:sqlite:" + this.dbPath);
            RuntimeSchema.initialize(connection);
        } catch (SQLException e) {
            runStore.close();
            throw e;
        }
    }

    public static Path defaultDbPath() {
        String configured = ConfigResolver.stringValue(
                "devcli.runtime.dir",
                "DEVCLI_RUNTIME_DIR",
                Path.of(System.getProperty("user.home"), ".devcli", "runtime").toString());
        return Path.of(configured).resolve("runtime.db");
    }

    @Override
    public RunRecord create(Submission submission) {
        return runStore.create(submission);
    }

    @Override
    public Optional<RunRecord> find(String id) {
        return runStore.find(id);
    }

    @Override
    public List<RunRecord> list(Source source, int limit) {
        return runStore.list(source, limit);
    }

    @Override
    public Optional<RunRecord> claimNext(Source source) {
        return runStore.claimNext(source);
    }

    @Override
    public boolean start(String id) {
        return runStore.start(id);
    }

    @Override
    public boolean complete(String id, String result) {
        return runStore.complete(id, result);
    }

    @Override
    public boolean fail(String id, String error) {
        return runStore.fail(id, error);
    }

    @Override
    public boolean reject(String id, String reason) {
        return runStore.reject(id, reason);
    }

    @Override
    public boolean cancel(String id, String reason) {
        return runStore.cancel(id, reason);
    }

    @Override
    public Optional<RunRecord> activeRun(String threadId) {
        return runStore.activeRun(threadId);
    }

    @Override
    public boolean requireRecovery(String id, String reason) {
        return runStore.requireRecovery(id, reason);
    }

    @Override
    public int recoverInterruptedBackgroundRuns(String reason) {
        return runStore.recoverInterruptedBackgroundRuns(reason);
    }

    @Override
    public RecoveryEvidenceRef upsertRecoveryEvidence(RecoveryEvidenceRef ref) {
        return runStore.upsertRecoveryEvidence(ref);
    }

    @Override
    public boolean transitionRecoveryEvidence(String runId, RecoveryEvidenceRef.Kind kind,
                                              String logicalKey, RecoveryEvidenceRef.State state) {
        return runStore.transitionRecoveryEvidence(runId, kind, logicalKey, state);
    }

    @Override
    public List<RecoveryEvidenceRef> listRecoveryEvidence(String runId, int limit) {
        return runStore.listRecoveryEvidence(runId, limit);
    }

    @Override
    public Path dbPath() {
        return dbPath;
    }

    public int importLegacyTasks(Path legacyDbPath) throws SQLException {
        return runStore.importLegacyTasks(legacyDbPath);
    }

    public synchronized String createThread() {
        String id = "thread_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO runtime_threads (id, active_branch_id, created_at) VALUES (?, 'main', ?)
                """)) {
            ps.setString(1, id);
            ps.setString(2, Instant.now().toString());
            ps.executeUpdate();
            insertBranch(id, "main", "main", "", 0);
            RunEvent event = new RunEvent.ThreadCreated(id);
            appendEvent(id, event.type(), RunEventJsonCodec.encode(event, ""));
            return id;
        } catch (SQLException e) {
            throw new IllegalStateException("创建 runtime thread 失败: " + e.getMessage(), e);
        }
    }

    public synchronized boolean exists(String threadId) {
        try (PreparedStatement ps = connection.prepareStatement("SELECT 1 FROM runtime_threads WHERE id = ?")) {
            ps.setString(1, threadId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取 runtime thread 失败: " + e.getMessage(), e);
        }
    }

    public synchronized String activeBranchId(String threadId) {
        ensureRootBranch(threadId);
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT active_branch_id FROM runtime_threads WHERE id = ?")) {
            ps.setString(1, threadId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getString(1) != null && !rs.getString(1).isBlank()) {
                    return rs.getString(1);
                }
            }
            return "main";
        } catch (SQLException e) {
            throw new IllegalStateException("读取 active branch 失败: " + e.getMessage(), e);
        }
    }

    synchronized String executionBranchId(String threadId) {
        var run = com.devcli.concurrent.CancellationContext.currentRun();
        return run != null && threadId.equals(run.threadId()) ? run.branchId() : activeBranchId(threadId);
    }

    public synchronized List<BranchRecord> branches(String threadId) {
        ensureRootBranch(threadId);
        List<BranchRecord> result = new ArrayList<>();
        String active = activeBranchId(threadId);
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT id, thread_id, name, parent_branch_id, fork_event_id, created_at
                FROM runtime_branches WHERE thread_id = ? ORDER BY created_at, id
                """)) {
            ps.setString(1, threadId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new BranchRecord(rs.getString("id"), rs.getString("thread_id"),
                            rs.getString("name"), rs.getString("parent_branch_id"),
                            rs.getLong("fork_event_id"), active.equals(rs.getString("id")),
                            Instant.parse(rs.getString("created_at"))));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取 runtime branches 失败: " + e.getMessage(), e);
        }
        return List.copyOf(result);
    }

    public synchronized BranchRecord createBranch(String threadId, String name, long fromEventId) {
        ensureRootBranch(threadId);
        String parentId = activeBranchId(threadId);
        List<RuntimeEvent> visible = events(threadId, 0);
        long fork = fromEventId <= 0
                ? visible.stream().mapToLong(RuntimeEvent::id).max().orElse(0L)
                : fromEventId;
        if (fork > 0 && visible.stream().noneMatch(event -> event.id() == fork)) {
            throw new IllegalArgumentException("fork event 不属于当前 branch: " + fork);
        }
        String id = "branch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        insertBranch(threadId, id, name == null || name.isBlank() ? id : name.trim(),
                parentId, fork);
        return branches(threadId).stream().filter(branch -> branch.id().equals(id)).findFirst().orElseThrow();
    }

    public synchronized BranchRecord createRootBranch(String threadId, String name) {
        ensureRootBranch(threadId);
        String parentId = activeBranchId(threadId);
        String id = "branch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        insertBranch(threadId, id, name == null || name.isBlank() ? id : name.trim(),
                parentId, 0);
        return branches(threadId).stream()
                .filter(branch -> branch.id().equals(id))
                .findFirst()
                .orElseThrow();
    }

    public synchronized void activateBranch(String threadId, String branchId) {
        ensureRootBranch(threadId);
        boolean belongs = branches(threadId).stream().anyMatch(branch -> branch.id().equals(branchId));
        if (!belongs) {
            throw new IllegalArgumentException("branch 不属于当前 thread: " + branchId);
        }
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE runtime_threads SET active_branch_id = ? WHERE id = ?")) {
            ps.setString(1, branchId);
            ps.setString(2, threadId);
            ps.executeUpdate();
            notifyAll();
        } catch (SQLException e) {
            throw new IllegalStateException("切换 runtime branch 失败: " + e.getMessage(), e);
        }
    }

    public synchronized AgentTurnInbox.Snapshot queueSnapshot(String threadId) {
        String branchId = executionBranchId(threadId);
        List<AgentTurnInbox.Item> steering = new ArrayList<>();
        List<AgentTurnInbox.Item> followUp = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT sequence, channel, text, created_at
                FROM runtime_queues
                WHERE thread_id = ? AND branch_id = ?
                ORDER BY sequence
                """)) {
            ps.setString(1, threadId);
            ps.setString(2, branchId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    AgentTurnInbox.Item item = new AgentTurnInbox.Item(
                            rs.getLong("sequence"),
                            AgentTurnInbox.Channel.valueOf(rs.getString("channel")),
                            rs.getString("text"),
                            Instant.parse(rs.getString("created_at")));
                    if (item.channel() == AgentTurnInbox.Channel.STEERING) steering.add(item);
                    else followUp.add(item);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取 runtime queue 失败: " + e.getMessage(), e);
        }
        return new AgentTurnInbox.Snapshot(steering, followUp,
                AgentTurnInbox.DEFAULT_CAPACITY);
    }

    public synchronized void saveQueueSnapshot(String threadId, AgentTurnInbox.Snapshot snapshot) {
        saveQueueSnapshot(threadId, executionBranchId(threadId), snapshot);
    }

    synchronized void saveQueueSnapshot(String threadId, String branchId, AgentTurnInbox.Snapshot snapshot) {
        try {
            connection.setAutoCommit(false);
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM runtime_queues WHERE thread_id = ? AND branch_id = ?")) {
                delete.setString(1, threadId);
                delete.setString(2, branchId);
                delete.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO runtime_queues(
                        thread_id, branch_id, sequence, channel, text, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?)
                    """)) {
                List<AgentTurnInbox.Item> items = new ArrayList<>();
                if (snapshot != null) {
                    items.addAll(snapshot.steering());
                    items.addAll(snapshot.followUp());
                }
                for (AgentTurnInbox.Item item : items) {
                    insert.setString(1, threadId);
                    insert.setString(2, branchId);
                    insert.setLong(3, item.sequence());
                    insert.setString(4, item.channel().name());
                    insert.setString(5, item.text());
                    insert.setString(6, item.queuedAt().toString());
                    insert.addBatch();
                }
                insert.executeBatch();
            }
            connection.commit();
        } catch (SQLException e) {
            try {
                connection.rollback();
            } catch (SQLException ignored) {
            }
            throw new IllegalStateException("写入 runtime queue 失败: " + e.getMessage(), e);
        } finally {
            try {
                connection.setAutoCommit(true);
            } catch (SQLException ignored) {
            }
        }
    }

    public synchronized long appendEvent(String threadId, String type, String data) {
        return appendEvent(threadId, executionBranchId(threadId), type, data);
    }

    public java.util.function.Function<Map<String, String>, com.devcli.tool.ToolOutput> preferenceObserver(
            String threadId, Path projectPath) {
        return new PreferenceObservations(this, connection, threadId, projectPath)::apply;
    }

    public synchronized long appendEvent(String threadId, String branchId, String type, String data) {
        var run = com.devcli.concurrent.CancellationContext.currentRun();
        return appendEvent(threadId, branchId, run == null ? "" : run.runId(), type, data);
    }

    synchronized long appendEvent(String threadId, String branchId, String turnId, String type, String data) {
        ensureOpen();
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO runtime_events (thread_id, branch_id, type, data, created_at, run_id)
                VALUES (?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, threadId);
            ps.setString(2, branchId);
            ps.setString(3, type);
            ps.setString(4, data == null ? "{}" : data);
            ps.setString(5, Instant.now().toString());
            ps.setString(6, turnId);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                long id = keys.next() ? keys.getLong(1) : 0;
                // SQLite JDBC commits this statement in auto-commit mode before returning.
                notifyAll();
                return id;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("写入 runtime event 失败: " + e.getMessage(), e);
        }
    }

    /** 返回当前 thread 最近一段未压缩事件的持久游标与内容哈希。 */
    public synchronized com.devcli.memory.ConversationHistoryCompactor.CompactionSourceCursor
    compactionSourceCursor(String threadId) {
        List<RuntimeEvent> visible = events(threadId, 0);
        long start = 0L;
        for (RuntimeEvent event : visible) {
            if (!"context.compacted".equals(event.type())) continue;
            try {
                JsonNode data = MAPPER.readTree(event.data());
                start = Math.max(start, data.path("source_event_end").asLong(0L));
            } catch (Exception ignored) {
                // 损坏的 compaction marker 不会扩大本次来源范围。
            }
        }
        long end = visible.stream().mapToLong(RuntimeEvent::id).max().orElse(0L);
        if (end <= start) {
            return com.devcli.memory.ConversationHistoryCompactor.CompactionSourceCursor.none();
        }
        return new com.devcli.memory.ConversationHistoryCompactor.CompactionSourceCursor(
                start + 1, end, RuntimeEvent.rangeHash(visible, start, end),
                List.of(), messageEventIdsByFingerprint(visible, start, end));
    }

    private static Map<String, Long> messageEventIdsByFingerprint(
            List<RuntimeEvent> visible, long start, long end) {
        Map<String, Long> result = new LinkedHashMap<>();
        boolean journal = visible.stream().anyMatch(event -> event.type().equals("context.seed"));
        for (RuntimeEvent event : visible) {
            if (event.id() <= start || event.id() > end) {
                continue;
            }
            if (!journal && "model.context".equals(event.type())) {
                RunEventJsonCodec.decodeModelContext(event.data()).ifPresent(context ->
                        context.messages().forEach(message -> result.put(
                                com.devcli.memory.CompactionFactExtractor.messageKey(
                                        message.toLlmMessage()), event.id())));
            } else if ("model.message".equals(event.type())) {
                RunEventJsonCodec.decodeModelMessage(event.data()).ifPresent(message ->
                        result.put(com.devcli.memory.CompactionFactExtractor.messageKey(
                                message.message().toLlmMessage()), event.id()));
            } else if (event.type().equals("context.seed") || event.type().equals("context.projection")) {
                var fact = RunEventJsonCodec.decodeConversationEvent(event.type(), event.data()).orElseThrow();
                var entries = fact instanceof RunEvent.ContextSeed seed ? seed.entries()
                        : ((RunEvent.ContextProjection) fact).entries();
                entries.stream().filter(entry -> entry.message() != null).forEach(entry -> result.put(
                        com.devcli.memory.CompactionFactExtractor.messageKey(entry.message().toLlmMessage()), event.id()));
            }
        }
        return Map.copyOf(result);
    }

    public synchronized CompactionContext compactionContext(String threadId, String projectId) {
        var cursor = compactionSourceCursor(threadId);
        long epoch = events(threadId, 0).stream().mapToLong(RuntimeEvent::id).max().orElse(0L);
        return CompactionContext.forTrigger(Integer.MAX_VALUE, projectId, threadId, epoch, epoch,
                cursor.eventStart(), cursor.eventEnd(), cursor.sourceHash(), null, List.of(), Map.of(),
                cursor.messageEventIds(), cursor.messageEventIdsByFingerprint());
    }


    public synchronized List<RuntimeEvent> events(String threadId, long afterId) {
        ensureOpen();
        List<BranchRecord> lineage = activeLineage(threadId);
        List<RuntimeEvent> result = new ArrayList<>();
        long cursor = Math.max(0, afterId);
        while (true) {
            List<RuntimeEvent> batch = RuntimeEventPage.read(connection, threadId, lineage, cursor, EVENT_FETCH_LIMIT);
            if (batch.isEmpty()) {
                break;
            }
            result.addAll(batch);
            cursor = batch.get(batch.size() - 1).id();
            if (batch.size() < EVENT_FETCH_LIMIT) {
                break;
            }
        }
        return List.copyOf(result);
    }

    /**
     * 查询游标之后当前活动分支可见的有界事件批次。
     * 每次 SQL 读取有上限，分支可见性在 SQL 条件中先于 LIMIT 生效。
     */
    public synchronized List<RuntimeEvent> events(String threadId, long afterId, int limit) {
        ensureOpen();
        return RuntimeEventPage.read(connection, threadId, activeLineage(threadId), Math.max(0, afterId),
                Math.max(1, Math.min(EVENT_FETCH_LIMIT, limit)));
    }

    /**
     * 在查询与等待之间持有同一监视器，避免错过提交后的唤醒；伪唤醒会回到查询循环。
     */
    public synchronized List<RuntimeEvent> awaitEvents(
            String threadId, long afterId, int limit, Duration timeout) throws InterruptedException {
        return awaitEvents(threadId, activeLineage(threadId), afterId, limit, timeout);
    }

    synchronized List<RuntimeEvent> awaitEvents(String threadId, List<BranchRecord> lineage,
            long afterId, int limit, Duration timeout) throws InterruptedException {
        long cursor = Math.max(0, afterId);
        long timeoutNanos = timeout == null ? 0 : Math.max(0, timeout.toNanos());
        long deadline = timeoutNanos > 0 ? System.nanoTime() + timeoutNanos : System.nanoTime();
        while (!closed) {
            List<RuntimeEvent> result = RuntimeEventPage.read(connection, threadId, lineage, cursor,
                    Math.max(1, Math.min(EVENT_FETCH_LIMIT, limit)));
            if (!result.isEmpty()) {
                return result;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return List.of();
            }
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        return List.of();
    }

    public synchronized boolean isClosed() {
        return closed;
    }


    /** 按真实运行身份读取请求审计；不受当前活动分支影响。 */
    public synchronized List<RuntimeEvent> contextEventsForRun(String runId) {
        List<RuntimeEvent> result = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT id, thread_id, branch_id, type, data, created_at FROM runtime_events
                WHERE (run_id = ? OR (json_valid(data) AND json_extract(data, '$.turn_id') = ?))
                    AND (type IN ('model.context', 'model.usage') OR
                       (type = 'agent.event' AND json_valid(data)
                        AND json_extract(data, '$.event_type') IN ('model.context', 'model.usage')))
                ORDER BY id
                """)) {
            ps.setString(1, runId);
            ps.setString(2, runId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(new RuntimeEvent(rs.getLong("id"), rs.getString("thread_id"),
                        rs.getString("branch_id"), rs.getString("type"), rs.getString("data"),
                        Instant.parse(rs.getString("created_at"))));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取运行上下文失败", e);
        }
        return List.copyOf(result);
    }

    /**
     * 按时间序返回指定 thread 已完成 turn 的输入/输出对（只取有 turn.completed 终态的完整 turn，
     * 失败/被拒的 turn 不进入历史）。事件 data 为写入端手拼 JSON，解析端容错：单条解析失败跳过并 warn。
     */
    public synchronized List<TurnRecord> turnHistory(String threadId) {
        return turnHistoryAfter(threadId, 0);
    }

    public synchronized List<TurnRecord> turnHistoryAfter(String threadId, long afterEventId) {
        List<RuntimeEvent> allEvents = events(threadId, Math.max(0, afterEventId));
        Map<String, String> inputs = new HashMap<>();
        Map<String, String> outputs = new HashMap<>();
        List<TurnRecord> history = new ArrayList<>();
        for (RuntimeEvent event : allEvents) {
            try {
                JsonNode data = MAPPER.readTree(event.data());
                String turnId = data.path("turn_id").asText("");
                if (turnId.isBlank()) {
                    continue;
                }
                switch (event.type()) {
                    case "turn.started" -> inputs.put(turnId, data.path("input").asText(""));
                    case "message.delta" -> outputs.merge(turnId, data.path("content").asText(""), String::concat);
                    case "turn.completed" -> {
                        String input = inputs.remove(turnId);
                        String output = outputs.remove(turnId);
                        if (input != null && !input.isBlank()) {
                            history.add(new TurnRecord(
                                    input, output == null ? "" : output, event.id()));
                        }
                    }
                    default -> { /* thread.created / turn.failed / turn.rejected 不进历史 */ }
                }
            } catch (Exception e) {
                log.warn("解析 runtime event 失败，跳过该事件: id={}, type={}", event.id(), event.type());
            }
        }
        return history;
    }

    /** 从消息事实和裁剪前工具结果重建原文，压缩快照不会覆盖这些事实。 */
    public synchronized List<LlmClient.Message> originalConversationMessages(String threadId) {
        return ConversationReplay.original(events(threadId, 0));
    }

    public synchronized ContextView contextView(String threadId) {
        Optional<RuntimeCheckpoint> checkpoint = latestCheckpoint(threadId);
        long coveredThrough = checkpoint.map(RuntimeCheckpoint::coveredThroughEventId).orElse(0L);
        List<RuntimeEvent> visible = events(threadId, 0);
        var context = ConversationReplay.context(visible, checkpoint.map(RuntimeCheckpoint::messages).orElse(List.of()), coveredThrough);
        long lastCompletedEventId = visible.stream().filter(event -> "turn.completed".equals(event.type()))
                .mapToLong(RuntimeEvent::id).max().orElse(0L);
        return new ContextView(
                context,
                ConversationReplay.userInputs(visible),
                ConversationReplay.journalEvents(visible),
                !context.isEmpty() && !ConversationReplay.hasCompleteUserInputs(visible),
                lastCompletedEventId,
                checkpoint);
    }

    public synchronized SessionProjection sessionProjection(String threadId) {
        List<RuntimeEvent> visible = events(threadId, 0);
        String branchId = activeBranchId(threadId);
        String logIdentity = projectionLogIdentity(threadId);
        long currentCursor = visible.stream().mapToLong(RuntimeEvent::id).max().orElse(0L);
        Optional<SessionProjection> cached = loadSessionProjection(threadId, branchId);
        SessionProjection base = cached
                .filter(value -> value.projectionVersion() == SESSION_PROJECTION_VERSION)
                .filter(value -> value.logIdentity().equals(logIdentity))
                .filter(value -> value.eventCursor() <= currentCursor)
                .orElse(null);
        if (base != null && base.eventCursor() == currentCursor) {
            return base;
        }

        SessionEventProjection accumulator = base == null
                ? new SessionEventProjection(logIdentity)
                : SessionEventProjection.from(base);
        long afterCursor = base == null ? 0L : base.eventCursor();
        for (RuntimeEvent event : visible) {
            if (event.id() > afterCursor) {
                accumulator.apply(event);
            }
        }
        SessionProjection projection = accumulator.finish(currentCursor);
        saveSessionProjection(threadId, branchId, projection);
        return projection;
    }

    private Optional<SessionProjection> loadSessionProjection(String threadId, String branchId) {
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT projection_version, log_identity, event_cursor, data_json
                FROM runtime_session_projections
                WHERE thread_id = ? AND branch_id = ?
                """)) {
            ps.setString(1, threadId);
            ps.setString(2, branchId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                try {
                    JsonNode data = MAPPER.readTree(rs.getString("data_json"));
                    SessionProjection projection = new SessionProjection(
                            rs.getInt("projection_version"),
                            rs.getString("log_identity"),
                            rs.getLong("event_cursor"),
                            data.path("title").asText(""),
                            data.path("state").asText("idle"),
                            data.path("input_tokens").asLong(0),
                            data.path("output_tokens").asLong(0),
                            data.path("cached_input_tokens").asLong(0),
                            data.path("estimated_cost_cny").asDouble(0D),
                            data.path("tool_calls").asLong(0),
                            data.path("tool_failures").asLong(0),
                            data.path("hook_calls").asLong(0),
                            data.path("hook_failures").asLong(0));
                    return Optional.of(projection);
                } catch (Exception corrupted) {
                    log.warn("runtime session projection 损坏，将从事件重建: thread={}, branch={}",
                            threadId, branchId);
                    return Optional.empty();
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取 runtime session projection 失败: " + e.getMessage(), e);
        }
    }

    private void saveSessionProjection(
            String threadId, String branchId, SessionProjection projection) {
        ObjectNode data = MAPPER.createObjectNode();
        data.put("title", projection.title());
        data.put("state", projection.state());
        data.put("input_tokens", projection.inputTokens());
        data.put("output_tokens", projection.outputTokens());
        data.put("cached_input_tokens", projection.cachedInputTokens());
        data.put("estimated_cost_cny", projection.estimatedCostCny());
        data.put("tool_calls", projection.toolCalls());
        data.put("tool_failures", projection.toolFailures());
        data.put("hook_calls", projection.hookCalls());
        data.put("hook_failures", projection.hookFailures());
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO runtime_session_projections(
                    thread_id, branch_id, projection_version, log_identity,
                    event_cursor, data_json, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(thread_id, branch_id) DO UPDATE SET
                    projection_version = excluded.projection_version,
                    log_identity = excluded.log_identity,
                    event_cursor = excluded.event_cursor,
                    data_json = excluded.data_json,
                    updated_at = excluded.updated_at
                """)) {
            ps.setString(1, threadId);
            ps.setString(2, branchId);
            ps.setInt(3, projection.projectionVersion());
            ps.setString(4, projection.logIdentity());
            ps.setLong(5, projection.eventCursor());
            ps.setString(6, data.toString());
            ps.setString(7, Instant.now().toString());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("写入 runtime session projection 失败: " + e.getMessage(), e);
        }
    }

    private String projectionLogIdentity(String threadId) {
        StringBuilder identity = new StringBuilder(threadId);
        for (BranchRecord branch : activeLineage(threadId)) {
            identity.append('|').append(branch.id()).append('@').append(branch.forkEventId());
        }
        return identity.toString();
    }



    public synchronized void saveCheckpoint(
            String threadId,
            long coveredThroughEventId,
            TurnRunner.CheckpointCandidate candidate) {
        if (candidate == null || candidate.messages().isEmpty() || coveredThroughEventId <= 0) return;
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO runtime_checkpoints (
                    thread_id, branch_id, covered_through_event_id, messages_json, summary,
                    metadata_json, message_tree_json, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setString(1, threadId);
            ps.setString(2, executionBranchId(threadId));
            ps.setLong(3, coveredThroughEventId);
            ps.setString(4, MAPPER.writeValueAsString(candidate.messages()));
            ps.setString(5, candidate.summary());
            ps.setString(6, MAPPER.writeValueAsString(candidate.metadata()));
            ps.setString(7, MAPPER.writeValueAsString(candidate.messageTree()));
            ps.setString(8, Instant.now().toString());
            ps.executeUpdate();
        } catch (Exception e) {
            throw new IllegalStateException("写入 runtime checkpoint 失败: " + e.getMessage(), e);
        }
    }

    public synchronized Optional<RuntimeCheckpoint> latestCheckpoint(String threadId) {
        List<BranchRecord> lineage = activeLineage(threadId);
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT id, thread_id, branch_id, covered_through_event_id, messages_json,
                       summary, metadata_json, created_at, message_tree_json
                FROM runtime_checkpoints
                WHERE thread_id = ?
                ORDER BY covered_through_event_id DESC, id DESC
                """)) {
            ps.setString(1, threadId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    try {
                        String branchId = rs.getString("branch_id");
                        if (!RuntimeEventPage.visible(lineage, branchId,
                                rs.getLong("covered_through_event_id"))) {
                            continue;
                        }
                        List<LlmClient.Message> messages = MAPPER.readValue(
                                rs.getString("messages_json"),
                                new TypeReference<List<LlmClient.Message>>() {});
                        CompactBoundaryMetadata metadata = MAPPER.readValue(
                                rs.getString("metadata_json"), CompactBoundaryMetadata.class);
                        List<TurnRunner.MessageTreeNode> messageTree = MAPPER.readValue(
                                rs.getString("message_tree_json"),
                                new TypeReference<List<TurnRunner.MessageTreeNode>>() {});
                        if (!"none".equalsIgnoreCase(metadata.projectionHash())) {
                            String actualProjectionHash = ContextProjectionBuilder.fingerprintOf(messages);
                            if (!metadata.projectionHash().equalsIgnoreCase(actualProjectionHash)) {
                                throw new IllegalStateException("checkpoint projection hash mismatch");
                            }
                        }
                        validateSnapshotReference(metadata);
                        if (metadata.sourceEventEnd() > 0
                                && !"none".equalsIgnoreCase(metadata.sourceHash())) {
                            List<RuntimeEvent> visible = events(threadId, 0);
                            long start = metadata.sourceEventStart();
                            long end = metadata.sourceEventEnd();
                            // sourceEventStart/sourceEventEnd 是闭区间；内部哈希函数的 start 参数为排除边界。
                            String actualSourceHash = RuntimeEvent.rangeHash(visible, Math.max(0L, start - 1L), end);
                            if (!metadata.sourceHash().equalsIgnoreCase(actualSourceHash)) {
                                throw new IllegalStateException("checkpoint source event hash mismatch");
                            }
                            if (!hasMatchingCompactionEvent(visible, metadata)) {
                                throw new IllegalStateException("checkpoint compaction event marker missing");
                            }
                        }
                        return Optional.of(new RuntimeCheckpoint(
                                rs.getLong("id"),
                                rs.getString("thread_id"),
                                branchId,
                                rs.getLong("covered_through_event_id"),
                                messages,
                                rs.getString("summary"),
                                metadata,
                                messageTree,
                                Instant.parse(rs.getString("created_at"))));
                    } catch (Exception corrupted) {
                        log.warn("解析 runtime checkpoint 失败，回退更早检查点: id={}, reason={}",
                                rs.getLong("id"), corrupted.getMessage());
                    }
                }
            }
            return Optional.empty();
        } catch (SQLException e) {
            throw new IllegalStateException("读取 runtime checkpoint 失败: " + e.getMessage(), e);
        }
    }

    private static boolean hasMatchingCompactionEvent(List<RuntimeEvent> visible,
                                                      CompactBoundaryMetadata metadata) {
        for (RuntimeEvent event : visible) {
            if (!"context.compacted".equals(event.type())) continue;
            try {
                JsonNode data = MAPPER.readTree(event.data());
                if (data.path("source_event_start").asLong(-1L) == metadata.sourceEventStart()
                        && data.path("source_event_end").asLong(-1L) == metadata.sourceEventEnd()
                        && metadata.sourceHash().equalsIgnoreCase(data.path("source_hash").asText(""))
                        && metadata.projectionHash().equalsIgnoreCase(data.path("projection_hash").asText(""))) {
                    return true;
                }
            } catch (Exception ignored) {
                // Ignore malformed markers and continue searching older valid ones.
            }
        }
        return false;
    }

    private static void validateSnapshotReference(CompactBoundaryMetadata metadata) throws Exception {
        if (metadata == null || metadata.snapshotRef() == null
                || metadata.snapshotRef().isBlank()
                || "none".equalsIgnoreCase(metadata.snapshotRef())) {
            return;
        }
        Path reference = Path.of(metadata.snapshotRef()).toAbsolutePath().normalize();
        CompactBoundarySnapshot snapshot = new CompactBoundarySnapshotStore(reference)
                .load().orElseThrow(() -> new IOException("compaction boundary snapshot missing"));
        if (!"none".equalsIgnoreCase(metadata.snapshotChecksum())
                && !metadata.snapshotChecksum().equalsIgnoreCase(snapshot.checksum())) {
            throw new IOException("compaction boundary snapshot checksum mismatch");
        }
        if (metadata.sourceEventEnd() > 0
                && (snapshot.sourceEventStart() != metadata.sourceEventStart()
                || snapshot.sourceEventEnd() != metadata.sourceEventEnd()
                || !metadata.sourceHash().equalsIgnoreCase(snapshot.sourceHash()))) {
            throw new IOException("compaction boundary snapshot source mismatch");
        }
    }


    synchronized List<BranchRecord> activeLineage(String threadId) {
        return RuntimeEventPage.lineage(branches(threadId), executionBranchId(threadId));
    }

    private void ensureRootBranch(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            throw new IllegalArgumentException("threadId is required");
        }
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT 1 FROM runtime_branches WHERE thread_id = ? AND id = 'main'")) {
            ps.setString(1, threadId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    insertBranch(threadId, "main", "main", "", 0);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("初始化 runtime root branch 失败: " + e.getMessage(), e);
        }
    }

    private void insertBranch(String threadId, String id, String name,
                              String parentBranchId, long forkEventId) {
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO runtime_branches(
                    id, thread_id, name, parent_branch_id, fork_event_id, created_at
                ) VALUES (?, ?, ?, ?, ?, ?)
                """)) {
            ps.setString(1, id);
            ps.setString(2, threadId);
            ps.setString(3, name);
            ps.setString(4, parentBranchId == null ? "" : parentBranchId);
            ps.setLong(5, Math.max(0, forkEventId));
            ps.setString(6, Instant.now().toString());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("写入 runtime branch 失败: " + e.getMessage(), e);
        }
    }



    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("RuntimeThreadStore 已关闭");
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        notifyAll();
        try {
            connection.close();
        } catch (SQLException ignored) {
        }
        runStore.close();
    }
}
