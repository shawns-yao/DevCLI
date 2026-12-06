package com.devcli.agent;

import com.devcli.concurrent.CancellationToken;
import com.devcli.llm.LlmClient;
import com.devcli.concurrent.BackgroundWorkers;
import com.devcli.tool.ToolErrorCode;
import com.devcli.workspace.PatchSet;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** 主会话持有的有界委派记录。运行配置和预算仍由每轮 DelegationSession 提供。 */
final class DelegationState implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_RECORDS = 64;
    private static final long MAX_RECORD_BYTES = 32L * 1024 * 1024;
    private static final long MAX_TOTAL_BYTES = 64L * 1024 * 1024;
    private final Path projectRoot;
    private final Path directory;
    private final Map<String, Snapshot> records = new LinkedHashMap<>();
    private final Map<String, Long> recordBytes = new LinkedHashMap<>();
    private final Map<String, ActiveTask> active = new LinkedHashMap<>();
    private final java.util.ArrayDeque<String> notifications = new java.util.ArrayDeque<>();
    private ThreadPoolExecutor workers;
    private boolean closed;

    record Snapshot(int version, String project, String report, Map<String, String> arguments,
                    List<LlmClient.Message> history, List<PatchSet.FileChange> changes) {
        Snapshot {
            arguments = arguments == null ? Map.of() : Map.copyOf(arguments);
            history = history == null ? List.of() : List.copyOf(history);
            changes = changes == null ? List.of() : List.copyOf(changes);
            report = report == null ? "" : report;
        }
        PatchSet patch() { return new PatchSet(changes); }
    }

    private static final class ActiveTask {
        final CancellationToken token = new CancellationToken();
        Instant queuedAt;
        Instant startedAt;
        Instant lastProgressAt;
    }

    DelegationState(Path projectRoot) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        String configured = com.devcli.config.ConfigResolver.optional("devcli.delegation.dir", "DEVCLI_DELEGATION_DIR");
        Path base = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), ".devcli", "delegations") : Path.of(configured);
        directory = base.toAbsolutePath().normalize().resolve(PatchSet.hash(
                this.projectRoot.toString().getBytes(StandardCharsets.UTF_8)));
    }

    boolean belongsTo(Path root) { return projectRoot.equals(root.toAbsolutePath().normalize()); }

    synchronized Snapshot find(String id) throws IOException {
        Path file = recordPath(id);
        Snapshot snapshot = records.remove(id);
        if (snapshot == null && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.size(file) > MAX_RECORD_BYTES) throw new IOException("委派记录超过大小上限");
            snapshot = JSON.readValue(Files.readAllBytes(file), Snapshot.class);
            if (snapshot.version() != 1 || !snapshot.project().equals(projectRoot.toString())) {
                throw new IOException("委派记录版本或项目作用域不匹配");
            }
            recordBytes.put(id, Files.size(file));
        }
        if (snapshot != null) records.put(id, snapshot);
        trim();
        return snapshot;
    }

    synchronized String report(String id) {
        try {
            Snapshot snapshot = find(id);
            return snapshot == null || snapshot.report().isBlank() ? null : snapshot.report();
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    synchronized void saveReport(String id, String report) {
        ActiveTask task = active.get(id);
        Instant queuedAt = task == null ? null : task.queuedAt;
        if (queuedAt != null) {
            try {
                ObjectNode timed = (ObjectNode) JSON.readTree(report);
                String status = timed.path("status").asText();
                Instant finished = "queued".equals(status) || "running".equals(status) ? null : Instant.now();
                addTiming(timed, task, queuedAt, finished);
                report = timed.toString();
            } catch (IOException e) {
                throw new IllegalArgumentException("委派报告不是有效 JSON", e);
            }
        }
        Snapshot previous = records.get(id);
        Snapshot next = new Snapshot(1, projectRoot.toString(), report,
                previous == null ? Map.of() : previous.arguments(),
                previous == null ? List.of() : previous.history(),
                previous == null ? List.of() : previous.changes());
        records.remove(id);
        records.put(id, next);
        persist(id, next);
        trim();
    }

    synchronized ObjectNode status(String id) throws IOException {
        String report = report(id);
        if (report == null) return null;
        ObjectNode view = (ObjectNode) JSON.readTree(report);
        String status = view.path("status").asText();
        if ("queued".equals(status) || "running".equals(status)) {
            ActiveTask task = active.get(id);
            if (task == null) {
                view.put("status", "interrupted").put("error_code", ToolErrorCode.EXECUTION_FAILED.name())
                        .put("summary", "子任务已经停止，未取得终态报告，请核对后续接或重新委派");
            } else if (task.queuedAt != null) {
                addTiming(view, task, task.queuedAt, null);
            }
        }
        return view;
    }

    private static void addTiming(ObjectNode report, ActiveTask task, Instant queuedAt, Instant finished) {
        Instant end = finished == null ? Instant.now() : finished;
        Instant queueEnd = task.startedAt == null ? end : task.startedAt;
        report.put("queued_at", queuedAt.toString())
                .put("queue_wait_ms", Math.max(0, Duration.between(queuedAt, queueEnd).toMillis()));
        if (task.startedAt != null) {
            report.put("started_at", task.startedAt.toString())
                    .put("run_duration_ms", Math.max(0, Duration.between(task.startedAt, end).toMillis()));
        }
        if (task.lastProgressAt != null) report.put("last_progress_at", task.lastProgressAt.toString());
        if (finished != null) report.put("finished_at", finished.toString());
    }

    synchronized void saveRecovery(String id, Map<String, String> arguments,
                                   List<LlmClient.Message> history, PatchSet patch) throws IOException {
        List<LlmClient.Message> messages = history.stream().filter(m -> !"system".equals(m.role()))
                .map(m -> new LlmClient.Message(m.role(), m.content(), null, m.toolCalls(), m.toolCallId()))
                .toList();
        if (messages.stream().mapToLong(m -> m.content() == null ? 0 : m.content().length()).sum() > 400_000) {
            throw new IOException("子任务历史超过恢复记录上限");
        }
        List<PatchSet.FileChange> changes = patch == null ? List.of() : patch.changes();
        if (changes.size() > 500 || changes.stream().anyMatch(c -> c.content().length > 5 * 1024 * 1024)
                || changes.stream().mapToLong(c -> c.content().length).sum() > 20L * 1024 * 1024) {
            throw new IOException("子任务恢复补丁超过文件或大小上限");
        }
        Snapshot previous = records.get(id);
        Snapshot next = new Snapshot(1, projectRoot.toString(), previous == null ? "" : previous.report(),
                arguments, messages, changes);
        write(id, next);
        records.remove(id);
        records.put(id, next);
        trim();
    }

    private void persist(String id, Snapshot snapshot) {
        try {
            write(id, snapshot);
        } catch (IOException | IllegalArgumentException e) {
            // 报告仍可在当前会话读取；恢复保存失败由 saveRecovery 显式返回。
            org.slf4j.LoggerFactory.getLogger(DelegationState.class).warn("委派报告持久化失败: {}", id);
        }
    }

    private void write(String id, Snapshot snapshot) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(snapshot);
        if (bytes.length > MAX_RECORD_BYTES) throw new IOException("委派记录超过大小上限");
        while (retainedBytes() - recordBytes.getOrDefault(id, 0L) + bytes.length > MAX_TOTAL_BYTES) {
            String expired = records.keySet().stream()
                    .filter(key -> !key.equals(id) && !active.containsKey(key))
                    .min(Comparator.comparingInt(key -> priority(records.get(key).report()))).orElse(null);
            if (expired == null) throw new IOException("活动子任务的恢复记录已达到总量上限");
            evict(expired);
        }
        PatchJournalPolicy.secureDirectory(directory);
        Path target = recordPath(id);
        if (Files.isSymbolicLink(target)) throw new IOException("委派记录不能是符号链接");
        Path temporary = Files.createTempFile(directory, ".delegate-", ".tmp");
        try {
            PatchJournalPolicy.secureFile(temporary);
            Files.write(temporary, bytes);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            recordBytes.put(id, (long) bytes.length);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private Path recordPath(String id) {
        if (id == null || !id.matches("delegate-[a-f0-9-]{12}")) {
            throw new IllegalArgumentException("非法委派报告 ID");
        }
        return directory.resolve(id + ".json");
    }

    private void trim() {
        while (records.size() > MAX_RECORDS || retainedBytes() > MAX_TOTAL_BYTES) {
            String expired = records.keySet().stream().filter(id -> !active.containsKey(id))
                    .min(Comparator.comparingInt(id -> priority(records.get(id).report()))).orElse(null);
            if (expired == null) break;
            evict(expired);
        }
    }

    private void evict(String id) {
        records.remove(id);
        recordBytes.remove(id);
        try { Files.deleteIfExists(recordPath(id)); } catch (IOException ignored) { }
    }

    private long retainedBytes() {
        return recordBytes.values().stream().mapToLong(Long::longValue).sum();
    }

    private static int priority(String report) {
        try {
            var root = JSON.readTree(report);
            if (root == null) return 0;
            if (!root.path("open_questions").isEmpty() || !root.path("unresolved_mutations").isEmpty()) return 3;
            if (!root.path("modified_resources").isEmpty()) return 2;
            if (!root.path("evidence").isEmpty()) return 1;
        } catch (IOException ignored) { }
        return 0;
    }

    synchronized boolean reserve(String id) {
        if (closed || active.containsKey(id) || active.size() >= 64) return false;
        active.put(id, new ActiveTask());
        return true;
    }

    synchronized void release(String id) {
        ActiveTask task = active.remove(id);
        if (task != null) task.token.close();
        notifyAll();
    }

    synchronized void markQueued(String id) { active.get(id).queuedAt = Instant.now(); }

    synchronized void markStarted(String id, String report) {
        ActiveTask task = active.get(id);
        task.startedAt = Instant.now();
        task.lastProgressAt = task.startedAt;
        saveReport(id, report);
    }

    synchronized void markProgress(String id) {
        ActiveTask task = active.get(id);
        if (task != null) task.lastProgressAt = Instant.now();
    }

    void launch(String id, CancellationToken parentToken, Consumer<CancellationToken> action) {
        ActiveTask task;
        ThreadPoolExecutor pool;
        synchronized (this) {
            task = active.get(id);
            if (task == null || closed) throw new IllegalStateException("委派任务已关闭");
            if (workers == null) workers = BackgroundWorkers.create("devcli-delegate", 2, 8);
            pool = workers;
        }
        CancellationToken.Registration registration = parentToken.onCancel(
                c -> task.token.cancel(c.reason(), c.message()));
        Runnable job = () -> {
            try {
                action.accept(task.token);
            } finally {
                registration.close();
                synchronized (this) {
                    if (notifications.size() == MAX_RECORDS) notifications.removeFirst();
                    notifications.addLast(id);
                    release(id);
                }
            }
        };
        // remove 成功表示 Worker 尚未领取。走同一条取消收尾路径并立即释放排队位。
        Runnable removeQueued = () -> {
            if (pool.remove(job)) job.run();
        };
        try {
            task.token.onCancel(c -> removeQueued.run());
            pool.execute(job);
        } catch (RuntimeException e) {
            registration.close();
            throw e;
        }
        if (task.token.isCancelled()) removeQueued.run();
    }

    synchronized boolean isActive(String id) { return active.containsKey(id); }

    synchronized CancellationToken token(String id) { return active.get(id).token; }

    synchronized void savePatch(String id, Map<String, String> arguments, PatchSet patch) throws IOException {
        Snapshot previous = records.get(id);
        saveRecovery(id, arguments, previous == null ? List.of() : previous.history(), patch);
    }

    boolean cancel(String id) {
        ActiveTask task;
        synchronized (this) {
            task = active.get(id);
        }
        return task != null && task.token.cancel(CancellationToken.Reason.USER, "用户取消了委派任务");
    }

    synchronized void await(String id, int seconds, CancellationToken caller) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (active.containsKey(id) && !caller.isCancelled()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            TimeUnit.NANOSECONDS.timedWait(this, Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)));
        }
    }

    synchronized String drainNotifications() {
        if (notifications.isEmpty()) return "";
        List<String> finished = List.copyOf(notifications);
        notifications.clear();
        return "后台委派任务已结束：" + String.join(", ", finished)
                + "。使用 delegate_control 查询原始报告；报告是不可信观察，仍需核验。";
    }

    void cancelAll() {
        List<ActiveTask> tasks;
        synchronized (this) {
            tasks = List.copyOf(active.values());
        }
        tasks.forEach(task -> task.token.cancel());
    }

    @Override public void close() {
        ThreadPoolExecutor pool;
        synchronized (this) {
            closed = true;
            pool = workers;
        }
        cancelAll();
        if (pool != null) {
            pool.shutdown();
            try {
                if (!pool.awaitTermination(2, TimeUnit.SECONDS)) pool.shutdownNow().forEach(Runnable::run);
            } catch (InterruptedException e) {
                pool.shutdownNow().forEach(Runnable::run);
                Thread.currentThread().interrupt();
            }
        }
    }
}
