package com.shadowbase;

import com.shadowbase.exception.UnsafeDdlException;
import com.shadowbase.metrics.MigrationMetrics;
import com.shadowbase.metrics.MigrationPhase;
import com.shadowbase.migration.CutoverService;
import com.shadowbase.migration.ThrottleController;
import com.shadowbase.model.MigrationRequest;
import com.shadowbase.parser.DdlParser;
import com.shadowbase.report.ReportExporter;
import com.shadowbase.resilience.RetryExecutor;
import com.shadowbase.validation.PreflightChecker;
import com.shadowbase.validation.PreflightReport;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** Exercises the major migration lifecycle components together without requiring PostgreSQL. */
public final class FullLifecycleIntegrationTest {
    private FullLifecycleIntegrationTest() {
    }

    public static void main(String[] args) throws Exception {
        runsLifecycleAndChecksRollbackSafety();
        System.out.println("FullLifecycleIntegrationTest passed");
    }

    private static void runsLifecycleAndChecksRollbackSafety() throws Exception {
        MigrationRequest request = DdlParser.parse(
                "ALTER TABLE public.users ADD COLUMN phone VARCHAR(20)");
        assertEquals("public.users", request.tableName(), "parsed live table");
        assertEquals("public._shadow_users", request.shadowTableName(), "parsed shadow table");
        assertThrows(UnsafeDdlException.class,
                () -> DdlParser.parse("ALTER TABLE users ADD COLUMN phone TEXT; DROP TABLE users"),
                "multiple statements must be rejected");

        PreflightReport preflight = PreflightChecker.runChecks(
                preflightConnection(), request, true);
        assertEquals(new PreflightReport(true, List.of(), List.of()), preflight,
                "safe preflight result");

        AtomicInteger retryAttempts = new AtomicInteger();
        long retryStartedAt = System.nanoTime();
        String retryResult = new RetryExecutor(3, 25).execute(() -> {
            if (retryAttempts.incrementAndGet() < 3) {
                throw new SQLException("simulated serialization failure", "40001");
            }
            return "succeeded after retries";
        });
        long retryElapsedMs = (System.nanoTime() - retryStartedAt) / 1_000_000;
        assertEquals("succeeded after retries", retryResult, "retry result");
        assertEquals(3, retryAttempts.get(), "transient retry attempts");
        if (retryElapsedMs < 50) {
            throw new AssertionError("Expected exponential retry backoff, elapsed "
                    + retryElapsedMs + " ms");
        }

        ThrottleController throttle = new ThrottleController();
        int initialBatchSize = throttle.getCurrentBatchSize();
        long initialDelayMs = throttle.getSleepDelayMs();
        throttle.adjustForLatency(150, 100);
        if (throttle.getCurrentBatchSize() >= initialBatchSize
                || throttle.getSleepDelayMs() <= initialDelayMs) {
            throw new AssertionError("Slow backfill latency should reduce the batch and add pacing");
        }
        int reducedBatchSize = throttle.getCurrentBatchSize();
        long increasedDelayMs = throttle.getSleepDelayMs();
        throttle.adjustForLatency(20, 100);
        if (throttle.getCurrentBatchSize() <= reducedBatchSize
                || throttle.getSleepDelayMs() >= increasedDelayMs) {
            throw new AssertionError("Fast backfill latency should increase batch size and ease pacing");
        }

        MigrationMetrics metrics = new MigrationMetrics();
        metrics.transitionTo(MigrationPhase.TRIGGER_SYNC);
        metrics.transitionTo(MigrationPhase.BACKFILLING);
        metrics.addBackfilledRows(250);
        metrics.addProcessedBatches(3);
        metrics.transitionTo(MigrationPhase.VERIFYING);
        metrics.addVerificationMismatches(0);
        metrics.measureCutoverLock(() -> { });
        metrics.complete();
        assertEquals(MigrationPhase.COMPLETED, metrics.getCurrentPhase(),
                "completed lifecycle phase");
        assertEquals(250L, metrics.getRowsBackfilled(), "backfilled rows");
        assertEquals(3L, metrics.getBatchesProcessed(), "backfill batches");

        verifyReports(request, metrics, preflight);
        verifyRollbackSafety();
    }

    private static void verifyReports(MigrationRequest request, MigrationMetrics metrics,
                                      PreflightReport preflight) throws IOException {
        Path outputDirectory = Files.createTempDirectory("shadowbase-lifecycle-test");
        try {
            Path jsonReport = ReportExporter.exportJsonReport(outputDirectory, request, metrics);
            Path markdownReport = ReportExporter.exportMarkdownReport(
                    outputDirectory, request, metrics, preflight);
            String json = Files.readString(jsonReport);
            String markdown = Files.readString(markdownReport);

            assertContains(json, "\"finalPhaseStatus\": \"COMPLETED\"", "JSON final status");
            assertContains(json, "\"totalRowsBackfilled\": 250", "JSON row count");
            assertContains(markdown, "| Preflight | Passed |", "Markdown preflight status");
            assertContains(markdown, "| Final phase status | COMPLETED |",
                    "Markdown final status");
        } finally {
            try (Stream<Path> reports = Files.list(outputDirectory)) {
                for (Path report : reports.toList()) {
                    Files.delete(report);
                }
            }
            Files.delete(outputDirectory);
        }
    }

    private static void verifyRollbackSafety() throws Exception {
        List<String> operations = new ArrayList<>();
        CutoverService cutover = new CutoverService();
        Connection connection = rollbackConnection(operations);

        assertThrows(IllegalArgumentException.class,
                () -> cutover.rollbackCutover(connection, "public.users", "archive._old_users"),
                "rollback across schemas must be rejected");
        assertEquals(List.of(), operations, "unsafe rollback must not mutate tables");

        String displacedTable = cutover.rollbackCutover(
                rollbackConnection(operations), "public.users", "public._old_users");
        assertEquals("public._failed_users", displacedTable, "displaced table name");
        assertBefore(operations, "LOCK TABLE public.users, public._old_users",
                "ALTER TABLE public.users RENAME TO _failed_users");
        assertBefore(operations, "ALTER TABLE public.users RENAME TO _failed_users",
                "ALTER TABLE public._old_users RENAME TO users");
        assertEquals(true, operations.contains("COMMIT"), "rollback transaction committed");
        assertEquals(true, operations.contains("AUTOCOMMIT true"),
                "connection auto-commit restored");
    }

    private static Connection preflightConnection() {
        InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "prepareStatement" -> preflightStatement((String) args[0]);
            case "getCatalog" -> "shadowbase";
            default -> throw new UnsupportedOperationException(method.getName());
        };
        return proxy(Connection.class, handler);
    }

    private static PreparedStatement preflightStatement(String sql) {
        List<Map<String, Object>> rows;
        if (sql.contains("pg_class relation")) {
            rows = List.of(row("table_schema", "public", "table_name", "users"));
        } else if (sql.contains("pg_constraint constraint_row")) {
            rows = List.of(row("exists", true));
        } else if (sql.contains("pg_stat_activity")) {
            rows = List.of();
        } else if (sql.contains("information_schema.table_constraints")) {
            rows = List.of();
        } else {
            throw new AssertionError("Unexpected preflight SQL: " + sql);
        }

        InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "setString", "close" -> null;
            case "executeQuery" -> resultSet(rows);
            default -> throw new UnsupportedOperationException(method.getName());
        };
        return proxy(PreparedStatement.class, handler);
    }

    private static Connection rollbackConnection(List<String> operations) {
        InvocationHandler statementHandler = (proxy, method, args) -> {
            if ("execute".equals(method.getName())) {
                operations.add((String) args[0]);
                return true;
            }
            if ("close".equals(method.getName())) {
                return null;
            }
            throw new UnsupportedOperationException(method.getName());
        };
        InvocationHandler connectionHandler = new InvocationHandler() {
            private boolean autoCommit = true;

            @Override
            public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                return switch (method.getName()) {
                    case "getAutoCommit" -> autoCommit;
                    case "setAutoCommit" -> {
                        autoCommit = (boolean) args[0];
                        operations.add("AUTOCOMMIT " + autoCommit);
                        yield null;
                    }
                    case "createStatement" -> proxy(Statement.class, statementHandler);
                    case "commit" -> {
                        operations.add("COMMIT");
                        yield null;
                    }
                    case "rollback" -> {
                        operations.add("ROLLBACK");
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                };
            }
        };
        return proxy(Connection.class, connectionHandler);
    }

    private static ResultSet resultSet(List<Map<String, Object>> rows) {
        InvocationHandler handler = new InvocationHandler() {
            private int index = -1;

            @Override
            public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                return switch (method.getName()) {
                    case "next" -> ++index < rows.size();
                    case "getString" -> value(args[0]).toString();
                    case "getBoolean" -> (Boolean) value(args[0]);
                    case "close" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                };
            }

            private Object value(Object column) {
                if (column instanceof Integer position) {
                    if (position != 1) {
                        throw new UnsupportedOperationException("Column index " + position);
                    }
                    return rows.get(index).values().iterator().next();
                }
                return rows.get(index).get(column.toString());
            }
        };
        return proxy(ResultSet.class, handler);
    }

    private static Map<String, Object> row(Object... values) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < values.length; index += 2) {
            result.put((String) values[index], values[index + 1]);
        }
        return result;
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static void assertBefore(List<String> operations, String first, String second) {
        int firstIndex = indexOf(operations, first);
        int secondIndex = indexOf(operations, second);
        if (firstIndex < 0 || secondIndex < 0 || firstIndex >= secondIndex) {
            throw new AssertionError("Expected " + first + " before " + second
                    + " in " + operations);
        }
    }

    private static int indexOf(List<String> values, String fragment) {
        for (int index = 0; index < values.size(); index++) {
            if (values.get(index).contains(fragment)) {
                return index;
            }
        }
        return -1;
    }

    private static void assertContains(String actual, String expected, String description) {
        if (!actual.contains(expected)) {
            throw new AssertionError(description + ": expected <" + expected + "> in <" + actual + ">");
        }
    }

    private static void assertEquals(Object expected, Object actual, String description) {
        if (!expected.equals(actual)) {
            throw new AssertionError(description + ": expected <" + expected + "> but was <"
                    + actual + ">");
        }
    }

    private static <T extends Throwable> void assertThrows(Class<T> expectedType,
                                                           ThrowingRunnable action,
                                                           String description) throws Exception {
        try {
            action.run();
        } catch (Exception actual) {
            if (expectedType.isInstance(actual)) {
                return;
            }
            throw new AssertionError(description + ": expected " + expectedType.getSimpleName()
                    + " but got " + actual, actual);
        }
        throw new AssertionError(description + ": expected " + expectedType.getSimpleName());
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
