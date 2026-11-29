package com.shadowbase.audit;

import com.shadowbase.metrics.MigrationMetrics;
import com.shadowbase.metrics.MigrationPhase;
import com.shadowbase.model.MigrationRequest;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Persists migration lifecycle records in PostgreSQL. */
public final class AuditLogRepository {
    private static final String AUDIT_TABLE = "_shadow_migration_history";

    public void initializeAuditTable(Connection conn) throws SQLException {
        Objects.requireNonNull(conn, "conn must not be null");
        String sql = "CREATE TABLE IF NOT EXISTS " + AUDIT_TABLE + " ("
                + "id SERIAL PRIMARY KEY, "
                + "table_name VARCHAR(128), "
                + "alter_ddl TEXT, "
                + "status VARCHAR(32), "
                + "rows_backfilled BIGINT, "
                + "cutover_lock_ms BIGINT, "
                + "started_at TIMESTAMP, "
                + "completed_at TIMESTAMP)";
        try (Statement statement = conn.createStatement()) {
            statement.execute(sql);
        }
    }

    public long recordMigrationStart(Connection conn, MigrationRequest request)
            throws SQLException {
        Objects.requireNonNull(conn, "conn must not be null");
        Objects.requireNonNull(request, "request must not be null");
        String sql = "INSERT INTO " + AUDIT_TABLE
                + " (table_name, alter_ddl, status, rows_backfilled, cutover_lock_ms, started_at)"
                + " VALUES (?, ?, 'IN_PROGRESS', 0, 0, CURRENT_TIMESTAMP)";
        try (PreparedStatement statement =
                     conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, request.tableName());
            statement.setString(2, request.rawSql());
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Could not insert migration audit record");
            }
            try (ResultSet generatedKeys = statement.getGeneratedKeys()) {
                if (!generatedKeys.next()) {
                    throw new SQLException("Migration audit insert did not return an id");
                }
                return generatedKeys.getLong(1);
            }
        }
    }

    public void recordMigrationCompletion(Connection conn, long auditId, MigrationMetrics metrics)
            throws SQLException {
        Objects.requireNonNull(conn, "conn must not be null");
        Objects.requireNonNull(metrics, "metrics must not be null");
        String status = terminalStatus(metrics.getCurrentPhase());
        Timestamp completedAt = metrics.getEndedAt() == null
                ? new Timestamp(System.currentTimeMillis())
                : Timestamp.from(metrics.getEndedAt());
        String sql = "UPDATE " + AUDIT_TABLE
                + " SET status = ?, rows_backfilled = ?, cutover_lock_ms = ?, completed_at = ?"
                + " WHERE id = ?";
        try (PreparedStatement statement = conn.prepareStatement(sql)) {
            statement.setString(1, status);
            statement.setLong(2, metrics.getRowsBackfilled());
            statement.setLong(3, metrics.getCutoverLockDurationMs());
            statement.setTimestamp(4, completedAt);
            statement.setLong(5, auditId);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Migration audit record not found: " + auditId);
            }
        }
    }

    public List<MigrationAuditRecord> fetchRecentMigrations(Connection conn, int limit)
            throws SQLException {
        Objects.requireNonNull(conn, "conn must not be null");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be a positive integer");
        }
        String sql = "SELECT id, table_name, alter_ddl, status, rows_backfilled, "
                + "cutover_lock_ms, started_at, completed_at FROM " + AUDIT_TABLE
                + " ORDER BY started_at DESC, id DESC LIMIT ?";
        List<MigrationAuditRecord> migrations = new ArrayList<>();
        try (PreparedStatement statement = conn.prepareStatement(sql)) {
            statement.setInt(1, limit);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    migrations.add(new MigrationAuditRecord(
                            results.getLong("id"),
                            results.getString("table_name"),
                            results.getString("alter_ddl"),
                            results.getString("status"),
                            results.getLong("rows_backfilled"),
                            results.getLong("cutover_lock_ms"),
                            results.getTimestamp("started_at"),
                            results.getTimestamp("completed_at")));
                }
            }
        }
        return List.copyOf(migrations);
    }

    private static String terminalStatus(MigrationPhase phase) {
        return switch (phase) {
            case COMPLETED -> "COMPLETED";
            case ROLLED_BACK -> "ROLLED_BACK";
            case FAILED -> "FAILED";
            default -> throw new IllegalStateException(
                    "Migration audit record cannot be completed in phase " + phase);
        };
    }

    public record MigrationAuditRecord(long id, String tableName, String alterDdl, String status,
                                       long rowsBackfilled, long cutoverLockMs,
                                       Timestamp startedAt, Timestamp completedAt) {
    }
}
