package com.devcli.agent;

import com.devcli.concurrent.CancellationContext;
import com.devcli.concurrent.RunBudgetLimits;
import com.devcli.config.ConfigResolver;
import com.devcli.context.TokenUsageFormatter;
import com.devcli.llm.LlmClient;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** 一次运行共享用量。子任务另计自己的执行轮数。 */
public final class AgentBudget {
    public enum ExitReason {
        WITHIN_BUDGET, WALL_CLOCK_BUDGET_EXCEEDED, HARD_ITERATION_LIMIT,
        ESTIMATED_COST_LIMIT, STAGNATION_DETECTED
    }

    private final RunBudgetLimits limits;
    private final SharedUsage usage;
    private int iteration;

    public AgentBudget(RunBudgetLimits limits) {
        this(limits, new SharedUsage());
    }

    private AgentBudget(RunBudgetLimits limits, SharedUsage usage) {
        this.limits = limits;
        this.usage = usage;
    }

    public static AgentBudget forCurrentRun() {
        var context = CancellationContext.currentRun();
        return new AgentBudget(context == null || context.budgetLimits() == null
                ? unattendedLimits() : context.budgetLimits());
    }

    public static RunBudgetLimits unattendedLimits() {
        int iterations = ConfigResolver.intValue("devcli.react.hard.max.iterations",
                "DEVCLI_REACT_HARD_MAX_ITERATIONS", 300, 1, Integer.MAX_VALUE);
        long wall = ConfigResolver.longValue("devcli.run.budget.max.wall.millis",
                "DEVCLI_RUN_BUDGET_MAX_WALL_MILLIS", TimeUnit.MINUTES.toMillis(45), 1,
                TimeUnit.NANOSECONDS.toMillis(Long.MAX_VALUE));
        String rawCost = ConfigResolver.optional("devcli.run.budget.max.estimated.cost.cny",
                "DEVCLI_RUN_BUDGET_MAX_ESTIMATED_COST_CNY");
        double cost = rawCost == null ? 0 : Double.parseDouble(rawCost);
        if (rawCost != null && cost <= 0) {
            throw new IllegalArgumentException("估算费用上限必须大于 0 元");
        }
        return new RunBudgetLimits(iterations, wall, cost);
    }

    public AgentBudget fork() {
        return new AgentBudget(limits, usage);
    }

    private static final class SharedUsage {
        final long startedAtNanos = System.nanoTime();
        long newInputTokens;
        long cachedInputTokens;
        long outputTokens;
        double estimatedCostCny;
        int iterations;
        boolean warningIssued;
    }

    int tryBeginIteration() {
        synchronized (usage) {
            if (check() != ExitReason.WITHIN_BUDGET) return 0;
            usage.iterations++;
            return ++iteration;
        }
    }

    double recordUsage(LlmClient client, LlmClient.ChatResponse response) {
        int input = Math.max(0, response.inputTokens());
        int cached = Math.max(0, Math.min(input, response.cachedInputTokens()));
        int output = Math.max(0, response.outputTokens());
        double cost = TokenUsageFormatter.estimatedCostCnyValue(client, input, output, cached);
        synchronized (usage) {
            usage.newInputTokens += input - cached;
            usage.cachedInputTokens += cached;
            usage.outputTokens += output;
            usage.estimatedCostCny += cost;
        }
        return cost;
    }

    String claimBudgetWarning() {
        synchronized (usage) {
            if (limits.maxIterations() == 0 || usage.warningIssued) return "";
            long elapsed = System.nanoTime() - usage.startedAtNanos;
            long wall = TimeUnit.MILLISECONDS.toNanos(limits.maxWallMillis());
            if (usage.iterations * 5L < limits.maxIterations() * 4L
                    && elapsed < wall - wall / 5
                    && (limits.maxEstimatedCostCny() == 0
                    || usage.estimatedCostCny < limits.maxEstimatedCostCny() * 0.8)) return "";
            usage.warningIssued = true;
            String warning = String.format(Locale.ROOT, "运行预算的一项已达到 80%%。剩余 %d 轮，约 %d 秒。",
                    limits.maxIterations() - usage.iterations,
                    TimeUnit.NANOSECONDS.toSeconds(Math.max(0, wall - elapsed)));
            return warning + "请优先交付现有修改和获准的检查。";
        }
    }

    public ExitReason check() {
        synchronized (usage) {
            ExitReason serviceLimit = serviceLimit();
            if (serviceLimit != ExitReason.WITHIN_BUDGET) return serviceLimit;
            if (limits.maxIterations() > 0 && usage.iterations >= limits.maxIterations()) {
                return ExitReason.HARD_ITERATION_LIMIT;
            }
            return ExitReason.WITHIN_BUDGET;
        }
    }

    ExitReason serviceLimit() {
        if (wallClockExpired()) return ExitReason.WALL_CLOCK_BUDGET_EXCEEDED;
        synchronized (usage) {
            if (limits.maxEstimatedCostCny() > 0 && usage.estimatedCostCny >= limits.maxEstimatedCostCny()) {
                return ExitReason.ESTIMATED_COST_LIMIT;
            }
        }
        return ExitReason.WITHIN_BUDGET;
    }

    boolean hasModelBudget() {
        return serviceLimit() == ExitReason.WITHIN_BUDGET;
    }

    boolean wallClockExpired() {
        return limits.maxWallMillis() > 0 && System.nanoTime() - usage.startedAtNanos
                >= TimeUnit.MILLISECONDS.toNanos(limits.maxWallMillis());
    }

    boolean interactive() {
        return limits.maxIterations() == 0;
    }

    public int iteration() {
        return iteration;
    }

    public long totalInputTokens() {
        synchronized (usage) { return usage.newInputTokens + usage.cachedInputTokens; }
    }

    public long totalOutputTokens() {
        synchronized (usage) { return usage.outputTokens; }
    }

    public long totalCachedInputTokens() {
        synchronized (usage) { return usage.cachedInputTokens; }
    }

    long newTokens() {
        synchronized (usage) { return usage.newInputTokens + usage.outputTokens; }
    }

    double estimatedCostCny() {
        synchronized (usage) { return usage.estimatedCostCny; }
    }

    public String describeExit(ExitReason reason) {
        return switch (reason) {
            case WITHIN_BUDGET -> "可继续执行";
            case WALL_CLOCK_BUDGET_EXCEEDED -> "达到运行总时限 " + limits.maxWallMillis() + " 毫秒";
            case HARD_ITERATION_LIMIT -> "达到共享轮数上限 " + limits.maxIterations() + " 轮";
            case ESTIMATED_COST_LIMIT -> String.format(Locale.ROOT,
                    "达到估算费用上限 ¥%.4f，当前估算 ¥%.4f", limits.maxEstimatedCostCny(), estimatedCostCny());
            case STAGNATION_DETECTED -> "提醒后仍出现相同工具调用和结果";
        };
    }
}
