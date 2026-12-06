package com.devcli.memory;

import java.util.LinkedHashSet;
import java.util.List;

/**
 * 压缩边界生成时的运行时状态快照。
 */
public record CompactBoundaryRuntimeState(
        List<String> loadedSkills,
        String mcpToolSnapshot,
        boolean postCompactRestoreEnabled
) {
    public static final CompactBoundaryRuntimeState EMPTY =
            new CompactBoundaryRuntimeState(List.of(), "none", false);

    public CompactBoundaryRuntimeState {
        loadedSkills = normalizeList(loadedSkills);
        mcpToolSnapshot = normalizeText(mcpToolSnapshot);
    }

    public CompactBoundaryRuntimeState withPostCompactRestoreEnabled(boolean enabled) {
        if (postCompactRestoreEnabled == enabled) {
            return this;
        }
        return new CompactBoundaryRuntimeState(loadedSkills, mcpToolSnapshot, enabled);
    }

    private static List<String> normalizeList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                normalized.add(value.trim().replaceAll("\\R+", " "));
            }
        }
        return List.copyOf(normalized);
    }

    private static String normalizeText(String value) {
        if (value == null || value.isBlank()) {
            return "none";
        }
        return value.trim().replaceAll("\\R+", " ");
    }
}
