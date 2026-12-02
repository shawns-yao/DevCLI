package com.devcli.runtime.store;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;

/** 按本机进程号和启动时间识别仍在执行的后台任务。 */
final class BackgroundRunRecovery {
    static final String OWNER = identity(ProcessHandle.current());

    private BackgroundRunRecovery() {}

    static void ensureOwnerColumn(Connection connection) throws SQLException {
        try (Statement schema = connection.createStatement()) {
            schema.execute("BEGIN IMMEDIATE");
            try {
                boolean exists;
                try (ResultSet columns = schema.executeQuery(
                        "SELECT 1 FROM pragma_table_info('runtime_runs') WHERE name = 'worker_instance'")) {
                    exists = columns.next();
                }
                if (!exists) {
                    schema.execute("ALTER TABLE runtime_runs ADD COLUMN worker_instance TEXT NOT NULL DEFAULT ''");
                }
                schema.execute("COMMIT");
            } catch (SQLException failure) {
                schema.execute("ROLLBACK");
                throw failure;
            }
        }
    }

    static int reconcile(Connection connection, String reason) throws SQLException {
        var interrupted = JsonNodeFactory.instance.arrayNode();
        try (Statement select = connection.createStatement();
             ResultSet records = select.executeQuery("""
                     SELECT DISTINCT worker_instance FROM runtime_runs
                     WHERE source = 'BACKGROUND' AND status = 'RUNNING'
                     """)) {
            while (records.next()) {
                String owner = records.getString(1);
                if (!alive(owner)) interrupted.add(owner);
            }
        }
        if (interrupted.isEmpty()) return 0;
        try (PreparedStatement update = connection.prepareStatement("""
                UPDATE runtime_runs SET status = 'RECOVERY_REQUIRED', recovery_reason = ?, error = ?,
                    finished_at = ?, updated_at = ?, version = version + 1
                WHERE source = 'BACKGROUND' AND status = 'RUNNING'
                    AND worker_instance IN (SELECT value FROM json_each(?))
                """)) {
            String now = Instant.now().toString();
            update.setString(1, reason);
            update.setString(2, reason);
            update.setString(3, now);
            update.setString(4, now);
            update.setString(5, interrupted.toString());
            return update.executeUpdate();
        }
    }

    private static String identity(ProcessHandle process) {
        return process.pid() + "@" + process.info().startInstant().map(Instant::toString).orElse("");
    }

    private static boolean alive(String owner) {
        if (owner.isEmpty()) return false;
        int separator = owner.indexOf('@');
        long pid = Long.parseLong(owner.substring(0, separator));
        return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).map(process -> {
            String started = owner.substring(separator + 1);
            return started.isEmpty() || process.info().startInstant()
                    .map(time -> time.toString().equals(started)).orElse(true);
        }).orElse(false);
    }
}
