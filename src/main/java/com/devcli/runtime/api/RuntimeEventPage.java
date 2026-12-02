package com.devcli.runtime.api;

import com.devcli.runtime.api.RuntimeThreadStore.BranchRecord;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 在活动分支的祖先边界内，按事件游标读取一页。 */
final class RuntimeEventPage {
    private RuntimeEventPage() {}

    static List<BranchRecord> lineage(List<BranchRecord> all, String branchId) {
        java.util.Map<String, BranchRecord> byId = new java.util.HashMap<>();
        for (BranchRecord branch : all) {
            byId.put(branch.id(), branch);
        }
        List<BranchRecord> reversed = new ArrayList<>();
        BranchRecord current = byId.get(branchId);
        while (current != null) {
            reversed.add(current);
            current = current.parentBranchId().isBlank()
                    ? null : byId.get(current.parentBranchId());
        }
        java.util.Collections.reverse(reversed);
        return List.copyOf(reversed);
    }

    static boolean visible(List<BranchRecord> lineage, String branchId, long eventId) {
        for (int index = 0; index < lineage.size(); index++) {
            BranchRecord branch = lineage.get(index);
            if (!branch.id().equals(branchId)) continue;
            long lowerExclusive = branch.forkEventId();
            long upperInclusive = index + 1 < lineage.size()
                    ? lineage.get(index + 1).forkEventId() : Long.MAX_VALUE;
            return eventId > lowerExclusive && eventId <= upperInclusive;
        }
        return false;
    }

    static List<RuntimeEvent> read(Connection connection, String threadId, List<BranchRecord> lineage,
                                   long afterId, int limit) {
        if (lineage.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT id, thread_id, branch_id, type, data, created_at
                FROM runtime_events
                WHERE thread_id = ? AND id > ? AND (
                """);
        for (int index = 0; index < lineage.size(); index++) {
            if (index > 0) {
                sql.append(" OR ");
            }
            sql.append("(branch_id = ? AND id > ? AND id <= ?)");
        }
        sql.append(" ) ORDER BY id ASC LIMIT ?");

        try (PreparedStatement ps = connection.prepareStatement(sql.toString())) {
            int parameter = 1;
            ps.setString(parameter++, threadId);
            ps.setLong(parameter++, Math.max(0, afterId));
            for (int index = 0; index < lineage.size(); index++) {
                BranchRecord branch = lineage.get(index);
                long upperInclusive = index + 1 < lineage.size()
                        ? lineage.get(index + 1).forkEventId() : Long.MAX_VALUE;
                ps.setString(parameter++, branch.id());
                ps.setLong(parameter++, branch.forkEventId());
                ps.setLong(parameter++, upperInclusive);
            }
            ps.setInt(parameter, Math.max(1, limit));
            List<RuntimeEvent> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new RuntimeEvent(
                            rs.getLong("id"),
                            rs.getString("thread_id"),
                            rs.getString("branch_id"),
                            rs.getString("type"),
                            rs.getString("data"),
                            Instant.parse(rs.getString("created_at"))));
                }
            }
            return List.copyOf(result);
        } catch (SQLException e) {
            throw new IllegalStateException("读取 runtime events 失败: " + e.getMessage(), e);
        }
    }
}
