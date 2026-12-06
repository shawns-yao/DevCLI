package com.devcli.runtime.api;

import com.devcli.agent.AgentBudget;
import com.devcli.concurrent.CancellationContext;
import com.devcli.concurrent.RunContext;
import com.devcli.concurrent.RunBudgetLimits;
import com.devcli.config.ConfigResolver;
import com.devcli.runtime.RunCoordinator;
import com.devcli.runtime.store.RunStore;
import com.devcli.event.RunEvent;
import com.devcli.agent.AgentTurnInbox;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.SynchronousQueue;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class RuntimeApiServer implements AutoCloseable {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int DEFAULT_HTTP_THREADS = 16;
    private static final int DEFAULT_TURN_THREADS = 2;
    private static final int DEFAULT_TURN_QUEUE_SIZE = 64;
    private static final int DEFAULT_SSE_BATCH_SIZE = 128;
    private static final int DEFAULT_SSE_HEARTBEAT_SECONDS = 15;

    private final RuntimeThreadStore store;
    private final RunCoordinator runCoordinator;
    private final TurnRunner runner;
    private final String apiKey;
    private final HttpServer server;
    private final ExecutorService httpExecutor;
    private final ThreadPoolExecutor turnExecutor;
    private final KeyedSerialExecutor serialTurnExecutor;
    private final ThreadPoolExecutor streamExecutor;
    private volatile boolean closed;
    private final Map<String, ActiveTurn> activeTurns = new ConcurrentHashMap<>();
    private final Map<String, RuntimeEventPublisher> waitingTurns = new java.util.HashMap<>();

    private record ActiveTurn(String id, RunContext context, RuntimeEventPublisher events) {}

    public RuntimeApiServer(RuntimeThreadStore store, TurnRunner runner, int port, String apiKey) throws IOException {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("Runtime API 需要配置 DEVCLI_RUNTIME_API_KEY 或 -Ddevcli.runtime.api.key");
        }
        this.store = store;
        this.runCoordinator = new RunCoordinator(store);
        this.runner = runner;
        this.apiKey = apiKey;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        int httpThreads = configuredPositiveInt("devcli.runtime.api.http.threads", DEFAULT_HTTP_THREADS);
        this.httpExecutor = Executors.newFixedThreadPool(httpThreads, daemonThreadFactory("devcli-runtime-api-http"));
        this.streamExecutor = new ThreadPoolExecutor(0, httpThreads, 30L, TimeUnit.SECONDS,
                new SynchronousQueue<>(), daemonThreadFactory("devcli-runtime-api-sse"));
        int turnThreads = configuredPositiveInt(
                "devcli.runtime.api.turn.threads", DEFAULT_TURN_THREADS);
        int turnQueueSize = configuredPositiveInt(
                "devcli.runtime.api.turn.queue", DEFAULT_TURN_QUEUE_SIZE);
        this.turnExecutor = new ThreadPoolExecutor(
                turnThreads,
                turnThreads,
                0L,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(turnQueueSize),
                daemonThreadFactory("devcli-runtime-api-turn"),
                new ThreadPoolExecutor.AbortPolicy());
        this.serialTurnExecutor = new KeyedSerialExecutor(
                turnExecutor, turnThreads + turnQueueSize);
        this.server.createContext("/v1/threads", this::handleThreads);
        this.server.setExecutor(httpExecutor);
    }

    public static String configuredApiKey() {
        return ConfigResolver.optional("devcli.runtime.api.key", "DEVCLI_RUNTIME_API_KEY");
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handleThreads(HttpExchange exchange) throws IOException {
        try {
            if (!authorized(exchange)) {
                writeJson(exchange, 401, "{\"error\":\"unauthorized\"}");
                return;
            }
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if ("POST".equals(method) && "/v1/threads".equals(path)) {
                String id = store.createThread();
                writeJson(exchange, 200, "{\"id\":\"" + id + "\",\"object\":\"thread\"}");
                return;
            }
            if ("POST".equals(method) && path.matches("/v1/threads/[^/]+/turns")) {
                handleTurn(exchange, threadId(path));
                return;
            }
            if ("POST".equals(method) && path.matches("/v1/threads/[^/]+/steer")) {
                handleQueue(exchange, threadId(path), AgentTurnInbox.Channel.STEERING);
                return;
            }
            if ("POST".equals(method) && path.matches("/v1/threads/[^/]+/follow-up")) {
                handleQueue(exchange, threadId(path), AgentTurnInbox.Channel.FOLLOW_UP);
                return;
            }
            if ("POST".equals(method) && path.matches("/v1/threads/[^/]+/queue/clear")) {
                handleClearQueue(exchange, threadId(path));
                return;
            }
            if ("POST".equals(method) && path.matches("/v1/threads/[^/]+/cancel")) {
                handleCancel(exchange, threadId(path));
                return;
            }
            if ("GET".equals(method) && path.matches("/v1/threads/[^/]+/events")) {
                handleEvents(exchange, threadId(path));
                return;
            }
            if ("GET".equals(method) && path.matches("/v1/threads/[^/]+")) {
                handleThreadProjection(exchange, threadId(path));
                return;
            }
            if ("GET".equals(method) && path.matches("/v1/threads/[^/]+/branches")) {
                handleBranches(exchange, threadId(path));
                return;
            }
            if ("POST".equals(method) && path.matches("/v1/threads/[^/]+/branches")) {
                handleCreateBranch(exchange, threadId(path));
                return;
            }
            if ("POST".equals(method)
                    && path.matches("/v1/threads/[^/]+/branches/[^/]+/activate")) {
                handleActivateBranch(exchange, threadId(path), branchId(path));
                return;
            }
            writeJson(exchange, 404, "{\"error\":\"not_found\"}");
        } catch (Exception e) {
            writeJson(exchange, 500, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        }
    }

    private void handleTurn(HttpExchange exchange, String threadId) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        JsonNode body = MAPPER.readTree(exchange.getRequestBody());
        String input = body.path("input").asText("");
        if (input.isBlank()) {
            writeJson(exchange, 400, "{\"error\":\"input_required\"}");
            return;
        }
        RunBudgetLimits limits;
        try {
            limits = turnBudget(body.path("budget"));
        } catch (IllegalArgumentException invalidBudget) {
            writeJson(exchange, 400, "{\"error\":\"invalid_budget\",\"message\":\""
                    + escape(invalidBudget.getMessage()) + "\"}");
            return;
        }
        String turnId = "turn_" + Long.toHexString(System.nanoTime());
        String branchId = store.activeBranchId(threadId);
        String status;
        synchronized (waitingTurns) {
            if (closed) {
                status = "server_shutdown";
            } else {
                RuntimeEventPublisher events = new RuntimeEventPublisher(store, threadId, branchId, turnId);
                runCoordinator.submitRuntime(turnId, threadId, branchId, input);
                waitingTurns.put(turnId, events);
                try {
                    serialTurnExecutor.execute(threadId, () -> runTurn(threadId, branchId, turnId, input, limits),
                            fatal -> failWaitingTurn(turnId));
                    status = "enqueued";
                } catch (RejectedExecutionException busy) {
                    waitingTurns.remove(turnId);
                    runCoordinator.reject(turnId, "runtime_busy");
                    events.emit(new RunEvent.TurnRejected("runtime_busy"));
                    status = "runtime_busy";
                }
            }
        }
        if (status.equals("enqueued")) {
            writeJson(exchange, 202, "{\"id\":\"" + turnId + "\",\"object\":\"turn\",\"status\":\"enqueued\"}");
        } else {
            writeJson(exchange, status.equals("server_shutdown") ? 503 : 429, "{\"error\":\"" + status + "\"}");
        }
    }

    private void failWaitingTurn(String turnId) {
        synchronized (waitingTurns) {
            var events = waitingTurns.remove(turnId);
            if (events != null && runCoordinator.fail(turnId, "fatal_runtime_error")) {
                events.emit(new RunEvent.TurnFailed("fatal_runtime_error"));
            }
        }
    }

    static RunBudgetLimits turnBudget(JsonNode budget) {
        RunBudgetLimits defaults = AgentBudget.unattendedLimits();
        if (budget.isMissingNode()) return defaults;
        if (!budget.isObject()) throw new IllegalArgumentException("budget 必须是对象");
        int iterations = (int) positiveBudgetInteger(budget, "max_iterations", defaults.maxIterations(),
                Integer.MAX_VALUE);
        long wallMillis = positiveBudgetInteger(budget, "max_wall_millis", defaults.maxWallMillis(),
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(Long.MAX_VALUE));
        JsonNode cost = budget.path("max_estimated_cost_cny");
        if (!cost.isMissingNode() && (!cost.isNumber() || !Double.isFinite(cost.doubleValue())
                || cost.doubleValue() <= 0)) {
            throw new IllegalArgumentException("max_estimated_cost_cny 必须是大于 0 的有限数字");
        }
        return new RunBudgetLimits(iterations, wallMillis,
                cost.isMissingNode() ? defaults.maxEstimatedCostCny() : cost.doubleValue());
    }

    private static long positiveBudgetInteger(JsonNode budget, String field, long fallback, long maximum) {
        JsonNode value = budget.path(field);
        if (value.isMissingNode()) return fallback;
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0
                || value.longValue() > maximum) {
            throw new IllegalArgumentException(field + " 必须是 1 到 " + maximum + " 之间的整数");
        }
        return value.longValue();
    }

    private void handleQueue(HttpExchange exchange, String threadId,
                             AgentTurnInbox.Channel channel) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        JsonNode body = MAPPER.readTree(exchange.getRequestBody());
        String input = body.path("input").asText("");
        if (input.isBlank()) {
            writeJson(exchange, 400, "{\"error\":\"input_required\"}");
            return;
        }
        TurnRunner.QueueResult result = channel == AgentTurnInbox.Channel.STEERING
                ? runner.enqueueSteering(threadId, input)
                : runner.enqueueFollowUp(threadId, input);
        if (result.reason().startsWith("当前 Runtime runner")) {
            writeJson(exchange, 501, "{\"error\":\"queue_not_supported\"}");
            return;
        }
        if (!result.accepted()) {
            writeJson(exchange, 400, "{\"error\":\""
                    + escape(result.reason()) + "\"}");
            return;
        }
        RunEvent.QueueUpdated event = new RunEvent.QueueUpdated(
                channel.name(), result.steeringPending(), result.followUpPending(), "enqueued");
        store.appendEvent(threadId, event.type(), RunEventJsonCodec.encode(event, ""));
        writeJson(exchange, 202, "{\"accepted\":true,\"channel\":\""
                + channel.name() + "\",\"steering_pending\":" + result.steeringPending()
                + ",\"follow_up_pending\":" + result.followUpPending() + "}");
    }

    private void handleClearQueue(HttpExchange exchange, String threadId) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        TurnRunner.QueueResult result = runner.clearQueue(threadId);
        if (!result.accepted()) {
            writeJson(exchange, 501, "{\"error\":\"queue_not_supported\"}");
            return;
        }
        RunEvent.QueueUpdated event = new RunEvent.QueueUpdated(
                "ALL", 0, 0, "cleared");
        store.appendEvent(threadId, event.type(), RunEventJsonCodec.encode(event, ""));
        writeJson(exchange, 200, "{\"cleared\":true}");
    }

    private void handleCancel(HttpExchange exchange, String threadId) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        boolean cancelled = false;
        ActiveTurn active = activeTurns.get(threadId);
        if (active != null) {
            synchronized (active) {
                if (activeTurns.get(threadId) == active) {
                    RunContext previous = CancellationContext.bind(active.context());
                    try {
                        active.context().cancel();
                        cancelled = runCoordinator.cancel(active.id(), "user_cancelled");
                        if (cancelled) runner.cancelCurrent(threadId);
                    } finally {
                        CancellationContext.restore(previous);
                    }
                }
            }
        }
        writeJson(exchange, 202, "{\"cancelled\":" + cancelled + "}");
    }

    private void runTurn(String threadId, String branchId, String turnId, String input, RunBudgetLimits limits) {
        ActiveTurn active;
        synchronized (waitingTurns) {
            var events = waitingTurns.remove(turnId);
            if (events == null || !runCoordinator.start(turnId)) return;
            var run = CancellationContext.startRunContext(runner.projectPath(), turnId, threadId, branchId,
                    runCoordinator.recoveryEvidenceSink(turnId, threadId, branchId), limits);
            active = new ActiveTurn(turnId, run, events);
            activeTurns.put(threadId, active);
        }
        try (RunContext run = active.context()) {
            runStartedTurn(threadId, input, active.events(), active);
        } catch (Error fatal) {
            synchronized (active) {
                if (activeTurns.get(threadId) == active && runCoordinator.fail(turnId, "fatal_runtime_error")) {
                    active.events().emit(new RunEvent.TurnFailed("fatal_runtime_error"));
                }
            }
            throw fatal;
        } finally {
            synchronized (active) {
                active.events().stop();
                activeTurns.remove(threadId, active);
            }
        }
    }

    private void runStartedTurn(String threadId, String input, RuntimeEventPublisher events, ActiveTurn active) {
        String turnId = active.id();
        TurnRunner.TurnResult runResult;
        String failure = null;
        try {
            String projectScope = runner instanceof RuntimeSessionTurnRunner
                    ? com.devcli.hitl.TrustedIntentContext.projectScope(active.context().projectPath()) : "";
            events.emit(new RunEvent.TurnStarted(input, projectScope));
            runResult = runner.run(threadId, input, events, active.context().budgetLimits());
            if (runResult == null) {
                runResult = TurnRunner.TurnResult.completed("");
            }
        } catch (Exception e) {
            failure = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            runResult = TurnRunner.TurnResult.completed("");
        }
        synchronized (active) {
            if (activeTurns.get(threadId) != active) return;
            RunEvent.ExecutionState execution = events.state();
            if (execution == RunEvent.ExecutionState.CANCELLED) {
                runCoordinator.cancel(turnId, "execution_cancelled");
            } else if (failure != null || execution == RunEvent.ExecutionState.FAILED
                    || execution == RunEvent.ExecutionState.BUDGET_EXCEEDED
                    || execution == RunEvent.ExecutionState.ITERATION_LIMIT_REACHED) {
                runCoordinator.fail(turnId, failure == null ? runResult.output() : failure);
            } else {
                runCoordinator.complete(turnId, runResult.output());
            }
            RunStore.RunRecord terminal = runCoordinator.find(turnId).orElseThrow();
            publishTerminal(threadId, events, runResult, terminal);
        }
    }

    private void publishTerminal(String threadId, RuntimeEventPublisher events, TurnRunner.TurnResult runResult,
                                 RunStore.RunRecord terminal) {
        if (terminal.status() == RunStore.Status.CANCELED) {
            events.emit(new RunEvent.TurnCompleted("cancelled"));
        } else if (terminal.status() == RunStore.Status.FAILED) {
            events.emit(new RunEvent.TurnFailed(terminal.error()));
        } else if (terminal.status() == RunStore.Status.COMPLETED) {
            if (!events.hasMessageDelta()) {
                events.emit(new RunEvent.MessageDelta(runResult.output()));
            }
            long completedEventId = events.publish(new RunEvent.TurnCompleted("completed"));
            persistCheckpoint(events, threadId, completedEventId, runResult.checkpoint());
        }
    }

    private void persistCheckpoint(RuntimeEventPublisher events, String threadId,
                                   long completedEventId,
                                   TurnRunner.CheckpointCandidate checkpoint) {
        if (checkpoint == null) return;
        try {
            store.saveCheckpoint(threadId, completedEventId, checkpoint);
            events.emit(new RunEvent.CheckpointCreated(
                    completedEventId,
                    checkpoint.metadata().preTokens(),
                    checkpoint.metadata().postTokens(),
                    checkpoint.metadata().semanticGuardStatus()));
        } catch (Exception e) {
            events.emit(new RunEvent.CheckpointFailed(completedEventId, e.getMessage()));
        }
    }

    private void handleEvents(HttpExchange exchange, String threadId) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        long after = Math.max(
                parseAfter(exchange.getRequestURI().getQuery()),
                parseCursor(exchange.getRequestHeaders().getFirst("Last-Event-ID")));
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        String accept = exchange.getRequestHeaders().getFirst("Accept");
        if (accept == null || !accept.toLowerCase(java.util.Locale.ROOT).contains("text/event-stream")) {
            byte[] body = formatSse(store.events(threadId, after)).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(body);
            }
            return;
        }
        try {
            var lineage = store.activeLineage(threadId);
            streamExecutor.execute(() -> streamEvents(exchange, threadId, lineage, after));
        } catch (RejectedExecutionException busy) {
            writeJson(exchange, 503, "{\"error\":\"event_streams_busy\"}");
        }
    }

    private void streamEvents(HttpExchange exchange, String threadId,
                              List<RuntimeThreadStore.BranchRecord> lineage, long cursor) {
        Duration heartbeat = Duration.ofSeconds(configuredPositiveInt(
                "devcli.runtime.api.sse.heartbeat.seconds", DEFAULT_SSE_HEARTBEAT_SECONDS));
        try (exchange) {
            exchange.sendResponseHeaders(200, 0);
            OutputStream output = exchange.getResponseBody();
            while (!closed && !store.isClosed()) {
                List<RuntimeEvent> events = store.awaitEvents(threadId, lineage, cursor, DEFAULT_SSE_BATCH_SIZE, heartbeat);
                if (closed || store.isClosed()) return;
                if (events.isEmpty()) {
                    output.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));
                } else {
                    output.write(formatSse(events).getBytes(StandardCharsets.UTF_8));
                    cursor = events.get(events.size() - 1).id();
                }
                output.flush();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException disconnected) {
            // 客户端断开时释放订阅线程。
        }
    }

    private void handleThreadProjection(HttpExchange exchange, String threadId) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        RuntimeThreadStore.SessionProjection projection = store.sessionProjection(threadId);
        var root = MAPPER.createObjectNode();
        root.put("id", threadId);
        root.put("object", "thread");
        root.put("active_branch_id", store.activeBranchId(threadId));
        root.put("projection_version", projection.projectionVersion());
        root.put("log_identity", projection.logIdentity());
        root.put("event_cursor", projection.eventCursor());
        root.put("title", projection.title());
        root.put("state", projection.state());
        var usage = root.putObject("usage");
        usage.put("input_tokens", projection.inputTokens());
        usage.put("output_tokens", projection.outputTokens());
        usage.put("cached_input_tokens", projection.cachedInputTokens());
        usage.put("estimated_cost_cny", projection.estimatedCostCny());
        var audit = root.putObject("audit");
        audit.put("tool_calls", projection.toolCalls());
        audit.put("tool_failures", projection.toolFailures());
        audit.put("hook_calls", projection.hookCalls());
        audit.put("hook_failures", projection.hookFailures());
        writeJson(exchange, 200, root.toString());
    }

    private void handleBranches(HttpExchange exchange, String threadId) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        var root = MAPPER.createObjectNode();
        root.put("active_branch_id", store.activeBranchId(threadId));
        var branches = root.putArray("branches");
        for (RuntimeThreadStore.BranchRecord branch : store.branches(threadId)) {
            var item = branches.addObject();
            item.put("id", branch.id());
            item.put("name", branch.name());
            item.put("parent_branch_id", branch.parentBranchId());
            item.put("fork_event_id", branch.forkEventId());
            item.put("active", branch.active());
            item.put("created_at", branch.createdAt().toString());
        }
        writeJson(exchange, 200, root.toString());
    }

    private void handleCreateBranch(HttpExchange exchange, String threadId) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        JsonNode body = MAPPER.readTree(exchange.getRequestBody());
        RuntimeThreadStore.BranchRecord branch = store.createBranch(
                threadId, body.path("name").asText(""), body.path("from_event_id").asLong(0));
        writeJson(exchange, 201, "{\"id\":\"" + branch.id()
                + "\",\"parent_branch_id\":\"" + branch.parentBranchId()
                + "\",\"fork_event_id\":" + branch.forkEventId() + "}");
    }

    private void handleActivateBranch(HttpExchange exchange, String threadId,
                                      String branchId) throws IOException {
        if (!store.exists(threadId)) {
            writeJson(exchange, 404, "{\"error\":\"thread_not_found\"}");
            return;
        }
        store.activateBranch(threadId, branchId);
        runner.resetSession(threadId);
        writeJson(exchange, 200, "{\"active_branch_id\":\"" + escape(branchId) + "\"}");
    }

    private boolean authorized(HttpExchange exchange) {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        String direct = exchange.getRequestHeaders().getFirst("X-DevCLI-API-Key");
        return ("Bearer " + apiKey).equals(auth) || apiKey.equals(direct);
    }

    private static String threadId(String path) {
        String[] parts = path.split("/");
        return parts.length >= 4 ? parts[3] : "";
    }

    private static String branchId(String path) {
        String[] parts = path.split("/");
        return parts.length >= 6 ? parts[5] : "";
    }

    private static long parseAfter(String query) {
        if (query == null || query.isBlank()) {
            return 0;
        }
        for (String part : query.split("&")) {
            if (part.startsWith("after=")) {
                return parseCursor(part.substring("after=".length()));
            }
        }
        return 0;
    }

    private static long parseCursor(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            return parsed < 0 ? 0 : parsed;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static String formatSse(List<RuntimeEvent> events) {
        StringBuilder sb = new StringBuilder();
        for (RuntimeEvent event : events) {
            sb.append("id: ").append(event.id()).append('\n');
            sb.append("event: ").append(event.type()).append('\n');
            sb.append("data: ").append(event.data()).append("\n\n");
        }
        return sb.toString();
    }


    private static void writeJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }

    private static int configuredPositiveInt(String propertyName, int defaultValue) {
        String environment = propertyName.toUpperCase(java.util.Locale.ROOT).replace('.', '_');
        return ConfigResolver.intValue(
                propertyName, environment, defaultValue, 1, Integer.MAX_VALUE);
    }

    private static ThreadFactory daemonThreadFactory(String prefix) {
        AtomicInteger threadId = new AtomicInteger();
        return r -> {
            Thread thread = new Thread(r, prefix + "-" + threadId.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    @Override
    public void close() {
        synchronized (waitingTurns) {
            closed = true;
            waitingTurns.forEach((id, events) -> {
                runCoordinator.reject(id, "server_shutdown");
                events.emit(new RunEvent.TurnRejected("server_shutdown"));
            });
            waitingTurns.clear();
        }
        server.stop(0);
        streamExecutor.shutdownNow();
        httpExecutor.shutdownNow();
        activeTurns.values().forEach(active -> active.context().cancel());
        turnExecutor.shutdownNow();
        try {
            turnExecutor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        activeTurns.forEach((threadId, active) -> {
            synchronized (active) {
                if (!activeTurns.remove(threadId, active)) return;
                String reason = "Runtime API 关闭时执行结果仍未确认，请核对运行证据。";
                if (store.requireRecovery(active.id(), reason)) {
                    active.events().emit(new RunEvent.SessionStateChanged(threadId, "recovery_required", reason));
                }
                active.events().stop();
            }
        });
    }

    int activeEventStreams() {
        return streamExecutor.getActiveCount();
    }
}
