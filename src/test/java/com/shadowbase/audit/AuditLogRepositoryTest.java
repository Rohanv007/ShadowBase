package com.shadowbase.audit;

import com.shadowbase.metrics.MigrationMetrics;
import com.shadowbase.parser.DdlParser;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class AuditLogRepositoryTest {
    private AuditLogRepositoryTest() {
    }

    public static void main(String[] args) throws Exception {
        DatabaseStub database = new DatabaseStub();
        AuditLogRepository repository = new AuditLogRepository();
        Connection connection = database.connection();

        repository.initializeAuditTable(connection);
        assertContains(database.createTableSql, "CREATE TABLE IF NOT EXISTS "
                + "_shadow_migration_history", "table initialization");

        String ddl = "ALTER TABLE users ADD COLUMN phone VARCHAR(20)";
        long auditId = repository.recordMigrationStart(connection, DdlParser.parse(ddl));
        assertEquals(41L, auditId, "generated audit id");
        assertEquals("users", database.insertParameters.get(1), "audited table name");
        assertEquals(ddl, database.insertParameters.get(2), "audited DDL");
        assertEquals("IN_PROGRESS", database.row.get("status"), "initial status");

        MigrationMetrics metrics = new MigrationMetrics();
        metrics.addBackfilledRows(12);
        metrics.complete();
        repository.recordMigrationCompletion(connection, auditId, metrics);
        assertEquals("COMPLETED", database.row.get("status"), "completion status");
        assertEquals(12L, database.row.get("rows_backfilled"), "backfilled rows");
        assertEquals(0L, database.row.get("cutover_lock_ms"), "cutover lock duration");
        if (!(database.row.get("completed_at") instanceof Timestamp)) {
            throw new AssertionError("Completion timestamp must be recorded");
        }

        List<AuditLogRepository.MigrationAuditRecord> recent =
                repository.fetchRecentMigrations(connection, 5);
        assertEquals(1, recent.size(), "recent migration count");
        assertEquals(auditId, recent.get(0).id(), "fetched audit id");
        assertEquals(ddl, recent.get(0).alterDdl(), "fetched migration DDL");
        assertEquals(12L, recent.get(0).rowsBackfilled(), "fetched row count");
        assertEquals(5, database.fetchLimit, "recent migration limit");

        MigrationMetrics rolledBackMetrics = new MigrationMetrics();
        rolledBackMetrics.markRolledBack();
        repository.recordMigrationCompletion(connection, auditId, rolledBackMetrics);
        assertEquals("ROLLED_BACK", database.row.get("status"), "rollback status");

        try {
            repository.fetchRecentMigrations(connection, 0);
            throw new AssertionError("A zero migration limit must be rejected");
        } catch (IllegalArgumentException expected) {
            assertContains(expected.getMessage(), "positive integer", "invalid migration limit");
        }

        System.out.println("AuditLogRepositoryTest passed");
    }

    private static void assertContains(String actual, String expected, String description) {
        if (actual == null || !actual.contains(expected)) {
            throw new AssertionError(description + ": expected <" + expected + "> in <" + actual + ">");
        }
    }

    private static void assertEquals(Object expected, Object actual, String description) {
        if (!expected.equals(actual)) {
            throw new AssertionError(description + ": expected <" + expected + "> but was <"
                    + actual + ">");
        }
    }

    private static final class DatabaseStub implements InvocationHandler {
        private final Map<String, Object> row = new HashMap<>();
        private final Map<Integer, Object> insertParameters = new HashMap<>();
        private String createTableSql;
        private int fetchLimit;

        private DatabaseStub() {
            row.put("id", 41L);
            row.put("table_name", "users");
            row.put("alter_ddl", "ALTER TABLE users ADD COLUMN phone VARCHAR(20)");
            row.put("status", "IN_PROGRESS");
            row.put("rows_backfilled", 0L);
            row.put("cutover_lock_ms", 0L);
            row.put("started_at", Timestamp.from(Instant.now()));
            row.put("completed_at", null);
        }

        private Connection connection() {
            return proxy(Connection.class, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            return switch (method.getName()) {
                case "createStatement" -> proxy(Statement.class, (statementProxy, statementMethod,
                        statementArgs) -> {
                    if ("execute".equals(statementMethod.getName())) {
                        createTableSql = (String) statementArgs[0];
                        return true;
                    }
                    return null;
                });
                case "prepareStatement" -> preparedStatement((String) args[0]);
                case "close" -> null;
                default -> throw new UnsupportedOperationException(method.getName());
            };
        }

        private PreparedStatement preparedStatement(String sql) {
            Map<Integer, Object> parameters = new HashMap<>();
            return proxy(PreparedStatement.class, (statementProxy, method, args) -> {
                if (method.getName().startsWith("set")) {
                    parameters.put((Integer) args[0], args[1]);
                    return null;
                }
                return switch (method.getName()) {
                    case "executeUpdate" -> {
                        if (sql.startsWith("INSERT")) {
                            insertParameters.putAll(parameters);
                        } else if (sql.startsWith("UPDATE")) {
                            row.put("status", parameters.get(1));
                            row.put("rows_backfilled", parameters.get(2));
                            row.put("cutover_lock_ms", parameters.get(3));
                            row.put("completed_at", parameters.get(4));
                        }
                        yield 1;
                    }
                    case "getGeneratedKeys" -> resultSet(Map.of(1, 41L));
                    case "executeQuery" -> {
                        fetchLimit = (Integer) parameters.get(1);
                        yield resultSet(row);
                    }
                    case "close" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                };
            });
        }

        private static ResultSet resultSet(Map<?, ?> values) {
            boolean[] returned = {false};
            return proxy(ResultSet.class, (resultProxy, method, args) -> switch (method.getName()) {
                case "next" -> {
                    if (returned[0]) {
                        yield false;
                    }
                    returned[0] = true;
                    yield true;
                }
                case "getLong" -> ((Number) values.get(args[0])).longValue();
                case "getString" -> values.get(args[0]);
                case "getTimestamp" -> values.get(args[0]);
                case "close" -> null;
                default -> throw new UnsupportedOperationException(method.getName());
            });
        }

        @SuppressWarnings("unchecked")
        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
        }
    }
}
