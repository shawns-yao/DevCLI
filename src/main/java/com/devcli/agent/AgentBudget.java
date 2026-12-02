package com.devcli.agent;

import com.devcli.tool.ToolContract;
import com.devcli.config.ConfigResolver;
import com.devcli.llm.LlmClient;
import com.devcli.context.ContextProfile;
import com.devcli.tool.ToolInvocationFingerprint;
import com.devcli.tool.ToolRegistry;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Agent 循环的退出预算。
 *
 * 设计目标是把"是否继续下一轮"的主导权交给 LLM 自己——只要它返回 content 不再调用工具，
 * 循环就退出。预算约束累计消耗、运行时长和重复动作。
 *
 * 1. Token 预算：累计 input + output token 超过阈值后强制收尾
 * 2. 停滞检测：连续 N 次工具调用使用完全相同的工具名 + 参数，判定为死循环
 * 3. 硬轮数兜底：累计迭代轮数超过 hardMaxIterations，作为兜底防御
 * 4. 时限：共享单调时钟，同一轮主 Agent 与委派共用，不再启动超出时限的模型或工具批次
 *
 * 这三个条件按"先到先触发"判定，任何一个命中都会让循环结束。
 *
 * 配置读取顺序（以 {@link #fromSystemProperties()} 为准）：
 * 1. 系统属性：{@code devcli.react.token.budget} / {@code devcli.react.stagnation.window} /
 *    {@code devcli.react.hard.max.iterations} / {@code devcli.run.budget.max.wall.millis}
 * 2. 默认值：token 预算 = min(模型窗口 × 4, 1,000,000) / 连续 3 次相同工具调用 / 100 轮 / 45 分钟
 */
public class AgentBudget {

    public enum ExitReason {
        WITHIN_BUDGET,
        TOKEN_BUDGET_EXCEEDED,
        WALL_CLOCK_BUDGET_EXCEEDED,
        STAGNATION_DETECTED,
        REPEATED_TOOL_ERROR,
        HARD_ITERATION_LIMIT,
        TOOL_CALL_LIMIT,
        TOOL_CYCLE_DETECTED,
        CONSECUTIVE_TOOL_FAILURES
    }

    private static final int DEFAULT_STAGNATION_WINDOW = 3;
    private static final int DEFAULT_HARD_MAX_ITERATIONS = 100;
    private static final int DEFAULT_WINDOW_MULTIPLIER = 4;
    private static final int DEFAULT_MAX_TOKEN_BUDGET = 1_000_000;

    private final int tokenBudget;
    private final int stagnationWindow;
    private final int hardMaxIterations;

    private final Deque<String> recentToolSignatures = new ArrayDeque<>();
    private final Deque<String> recentToolErrorSignatures = new ArrayDeque<>();
    private int iteration;
    private final SharedUsage usage;
    private boolean stagnant;
    private boolean repeatedToolError;
    private String repeatedToolErrorSignature = "";
    private final int maxToolCalls;
    private final int maxCallsPerTool;
    private final int maxConsecutiveFailures;
    private int consecutiveFailures;
    private boolean toolCycle;

    public AgentBudget(int tokenBudget, int stagnationWindow, int hardMaxIterations) {
        this(tokenBudget, stagnationWindow, hardMaxIterations, new SharedUsage());
    }

    private AgentBudget(int tokenBudget, int stagnationWindow, int hardMaxIterations, SharedUsage usage) {
        if (tokenBudget <= 0) {
            throw new IllegalArgumentException("tokenBudget must be positive");
        }
        if (stagnationWindow < 2) {
            throw new IllegalArgumentException("stagnationWindow must be >= 2");
        }
        if (hardMaxIterations <= 0) {
            throw new IllegalArgumentException("hardMaxIterations must be positive");
        }
        this.tokenBudget = tokenBudget;
        this.stagnationWindow = stagnationWindow;
        this.hardMaxIterations = hardMaxIterations;
        this.usage = usage;
        this.maxToolCalls = usage.maxToolCalls;
        this.maxCallsPerTool = usage.maxCallsPerTool;
        this.maxConsecutiveFailures = usage.maxConsecutiveFailures;
    }

    /** 子循环独立检测重复动作，但不能通过委派重置父任务的 Token 和总轮数。 */
    public AgentBudget fork() {
        return new AgentBudget(tokenBudget, stagnationWindow, hardMaxIterations, usage);
    }

    private static final class SharedUsage {
        final long startedAtNanos = System.nanoTime();
        final long maxWallMillis = ConfigResolver.longValue(
                "devcli.run.budget.max.wall.millis", "DEVCLI_RUN_BUDGET_MAX_WALL_MILLIS",
                TimeUnit.MINUTES.toMillis(45), 1L, TimeUnit.NANOSECONDS.toMillis(Long.MAX_VALUE));
        final int maxToolCalls = readIntProperty("devcli.tool.budget.max.calls", 20);
        final int maxCallsPerTool = readIntProperty("devcli.tool.budget.max.per.tool", maxToolCalls);
        final int maxConsecutiveFailures = readIntProperty("devcli.tool.budget.max.consecutive.failures", 3);
        int inputTokens;
        int outputTokens;
        int cachedInputTokens;
        int iterations;
        int toolCalls;
        final Map<String, Integer> callsPerTool = new HashMap<>();
        boolean toolLimitExceeded;
    }

    public static AgentBudget fromSystemProperties() {
        return fromLlmClient(null);
    }

    public static AgentBudget fromLlmClient(LlmClient llmClient) {
        int contextWindow = ContextProfile.from(llmClient).maxContextWindow();
        int defaultTokenBudget = (int) Math.min(DEFAULT_MAX_TOKEN_BUDGET,
                Math.max((long) contextWindow, (long) contextWindow * DEFAULT_WINDOW_MULTIPLIER));
        return new AgentBudget(
                readIntProperty("devcli.react.token.budget", defaultTokenBudget),
                readIntProperty("devcli.react.stagnation.window", DEFAULT_STAGNATION_WINDOW),
                readIntProperty("devcli.react.hard.max.iterations", DEFAULT_HARD_MAX_ITERATIONS)
        );
    }

    /** 进入新一轮迭代，返回当前轮次（从 1 开始）。 */
    public int beginIteration() {
        synchronized (usage) {
            usage.iterations++;
            return ++iteration;
        }
    }

    int tryBeginIteration() {
        synchronized (usage) {
            return check() == ExitReason.WITHIN_BUDGET ? beginIteration() : 0;
        }
    }

    public void recordTokens(int inputTokens, int outputTokens) {
        recordTokens(inputTokens, outputTokens, 0);
    }

    public void recordTokens(int inputTokens, int outputTokens, int cachedInputTokens) {
        synchronized (usage) {
            usage.inputTokens += Math.max(0, inputTokens);
            usage.outputTokens += Math.max(0, outputTokens);
            usage.cachedInputTokens += Math.max(0, cachedInputTokens);
        }
    }

    /**
     * 记录本轮工具调用签名并判断是否进入停滞。
     *
     * 停滞条件：最近 stagnationWindow 轮的"工具名 + 参数"完全相同；
     * Bug #3 修复：如果后续工具签名变化，应该重置 stagnant 标志，允许 LLM 自我纠正。
     */
    public void recordToolCalls(List<LlmClient.ToolCall> toolCalls) {
        if (toolCalls == null || toolCalls.isEmpty()) {
            recentToolSignatures.clear();
            stagnant = false;  // 重置停滞标志
            return;
        }
        String signature = signatureOf(toolCalls);
        recentToolSignatures.addLast(signature);
        while (recentToolSignatures.size() > stagnationWindow) {
            recentToolSignatures.removeFirst();
        }
        if (recentToolSignatures.size() == stagnationWindow) {
            String first = recentToolSignatures.peekFirst();
            stagnant = recentToolSignatures.stream().allMatch(sig -> sig.equals(first));
        } else {
            // 窗口未满时，不能判定为停滞
            stagnant = false;
        }
    }

    public void recordToolResult(ToolContract.ToolExecutionResult result) {
        if (result == null) {
            resetToolErrorWindow();
            return;
        }
        consecutiveFailures = result.status() == com.devcli.tool.ToolStatus.SUCCESS
                ? 0 : consecutiveFailures + 1;
        recordToolError(result.name(), ToolErrorClassifier.classify(result.status(), result.errorCode()));
    }

    /** Reserve a whole batch atomically before any executor runs, including child loops. */
    public boolean reserveToolCalls(List<LlmClient.ToolCall> calls) {
        synchronized (usage) {
            Map<String, Integer> requested = new HashMap<>();
            for (var call : calls) requested.merge(call.function().name(), 1, Integer::sum);
            if (usage.toolLimitExceeded || calls.size() > maxToolCalls - usage.toolCalls
                    || requested.entrySet().stream().anyMatch(entry ->
                    entry.getValue() > maxCallsPerTool - usage.callsPerTool.getOrDefault(entry.getKey(), 0))) {
                usage.toolLimitExceeded = true;
                return false;
            }
            usage.toolCalls += calls.size();
            requested.forEach((name, count) -> usage.callsPerTool.merge(name, count, Integer::sum));
            return true;
        }
    }

    void recordToolCycle(boolean detected) {
        toolCycle |= detected;
    }

    /** 兼容尚未迁移的文本结果入口。 */
    public void recordToolResult(String toolName, String result) {
        recordToolError(toolName, ToolErrorClassifier.classify(result));
    }

    private void recordToolError(String toolName, String category) {
        if (category == null || category.isBlank()) {
            resetToolErrorWindow();
            return;
        }
        String signature = (toolName == null ? "" : toolName) + "|" + category;
        recentToolErrorSignatures.addLast(signature);
        while (recentToolErrorSignatures.size() > stagnationWindow) {
            recentToolErrorSignatures.removeFirst();
        }
        if (recentToolErrorSignatures.size() == stagnationWindow) {
            String first = recentToolErrorSignatures.peekFirst();
            repeatedToolError = recentToolErrorSignatures.stream().allMatch(sig -> sig.equals(first));
            if (repeatedToolError) {
                repeatedToolErrorSignature = first;
            }
        } else {
            // Bug #3 修复：窗口未满时，重置标志
            repeatedToolError = false;
            repeatedToolErrorSignature = "";
        }
    }

    private void resetToolErrorWindow() {
        recentToolErrorSignatures.clear();
        repeatedToolError = false;
        repeatedToolErrorSignature = "";
    }

    /**
     * 清除停滞标志但保留签名窗口：advisory 提醒（{@link RepeatToolAdvisor}）已注入时调用，
     * 给模型一次自我纠正机会；若下一轮仍重复相同调用，{@code recordToolCalls} 会重新置位，
     * 由调用方在提醒阈值用尽后停止调用本方法，让停滞检测作为最终兜底熔断。
     */
    public void resetStagnation() {
        stagnant = false;
    }

    public ExitReason check() {
        if (wallClockExpired()) return ExitReason.WALL_CLOCK_BUDGET_EXCEEDED;
        synchronized (usage) {
            if (usage.toolLimitExceeded) return ExitReason.TOOL_CALL_LIMIT;
        }
        if (toolCycle) return ExitReason.TOOL_CYCLE_DETECTED;
        if (consecutiveFailures >= maxConsecutiveFailures) return ExitReason.CONSECUTIVE_TOOL_FAILURES;
        if (stagnant) {
            return ExitReason.STAGNATION_DETECTED;
        }
        if (repeatedToolError) {
            return ExitReason.REPEATED_TOOL_ERROR;
        }
        synchronized (usage) {
            if ((long) usage.inputTokens + usage.outputTokens >= tokenBudget) {
                return ExitReason.TOKEN_BUDGET_EXCEEDED;
            }
            if (usage.iterations >= hardMaxIterations) {
                return ExitReason.HARD_ITERATION_LIMIT;
            }
        }
        return ExitReason.WITHIN_BUDGET;
    }

    public int iteration() {
        return iteration;
    }

    public int totalInputTokens() {
        synchronized (usage) { return usage.inputTokens; }
    }

    public int totalOutputTokens() {
        synchronized (usage) { return usage.outputTokens; }
    }

    public int totalCachedInputTokens() {
        synchronized (usage) { return usage.cachedInputTokens; }
    }

    public int tokenBudget() {
        return tokenBudget;
    }

    boolean wallClockExpired() {
        return System.nanoTime() - usage.startedAtNanos >= TimeUnit.MILLISECONDS.toNanos(usage.maxWallMillis);
    }

    boolean hasModelBudget() {
        synchronized (usage) {
            return !wallClockExpired() && (long) usage.inputTokens + usage.outputTokens < tokenBudget;
        }
    }

    public int hardMaxIterations() {
        return hardMaxIterations;
    }

    public int stagnationWindow() {
        return stagnationWindow;
    }

    public String describeExit(ExitReason reason) {
        return switch (reason) {
            case WITHIN_BUDGET -> "未触发兜底条件";
            case TOKEN_BUDGET_EXCEEDED -> String.format(Locale.ROOT,
                    "Token 预算已用尽（%d / %d），任务被强制收尾",
                    (long) totalInputTokens() + totalOutputTokens(), tokenBudget);
            case WALL_CLOCK_BUDGET_EXCEEDED -> String.format(Locale.ROOT,
                    "运行达到时限（%d 毫秒），任务被强制收尾", usage.maxWallMillis);
            case STAGNATION_DETECTED -> String.format(Locale.ROOT,
                    "检测到连续 %d 轮重复的工具调用，疑似死循环，已强制收尾",
                    stagnationWindow);
            case REPEATED_TOOL_ERROR -> String.format(Locale.ROOT,
                    "检测到连续 %d 轮重复的工具错误（%s），已停止重试并强制收尾",
                    stagnationWindow, repeatedToolErrorSignature);
            case HARD_ITERATION_LIMIT -> String.format(Locale.ROOT,
                    "达到硬轮数上限（%d），已强制收尾", hardMaxIterations);
            case TOOL_CALL_LIMIT -> String.format(Locale.ROOT,
                    "工具调用额度不足（总调用上限 %d，单工具上限 %d），本批工具未执行",
                    maxToolCalls, maxCallsPerTool);
            case TOOL_CYCLE_DETECTED -> "检测到相同只读调用和结果连续形成三个周期，已停止执行链；请根据已有证据收尾或明确新的观察目标";
            case CONSECUTIVE_TOOL_FAILURES -> String.format(Locale.ROOT,
                    "连续 %d 次工具调用失败，已停止执行链", maxConsecutiveFailures);
        };
    }

    private static String signatureOf(List<LlmClient.ToolCall> toolCalls) {
        StringBuilder sb = new StringBuilder();
        for (LlmClient.ToolCall tc : toolCalls) {
            sb.append(ToolInvocationFingerprint.of(
                    tc.function().name(), tc.function().arguments())).append(';');
        }
        return sb.toString();
    }

    private static int readIntProperty(String key, int defaultValue) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
