package com.devcli.concurrent;

/** 当前运行的调用方限制。交互运行用全零表示无累计限制。 */
public record RunBudgetLimits(int maxIterations, long maxWallMillis, double maxEstimatedCostCny) {
    public RunBudgetLimits {
        if (maxIterations < 0 || maxWallMillis < 0 || !Double.isFinite(maxEstimatedCostCny)
                || maxEstimatedCostCny < 0) throw new IllegalArgumentException("无效的运行上限");
    }

    public static RunBudgetLimits interactive() {
        return new RunBudgetLimits(0, 0, 0);
    }
}
