package com.shadowbase.validation;

import com.shadowbase.exception.PreflightBlockedException;
import com.shadowbase.model.MigrationRequest;
import com.shadowbase.parser.DdlParser;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class PreflightCheckerTest {
    private PreflightCheckerTest() {
    }

    public static void main(String[] args) throws Exception {
        passesWhenCatalogIsSafe();
        blocksLongTransactionsAndCutoverForeignKeys();
        warnsAboutForeignKeysWithoutCutover();
        rejectsMissingIdPrimaryKey();
        System.out.println("PreflightCheckerTest passed");
    }

    private static void passesWhenCatalogIsSafe() throws Exception {
        PreflightReport report = PreflightChecker.runChecks(
                connection(true, List.of(), List.of()), request(), false);
        assertEquals(new PreflightReport(true, List.of(), List.of()), report,
                "safe catalog report");
    }

    private static void blocksLongTransactionsAndCutoverForeignKeys() throws Exception {
        try {
            PreflightChecker.runChecks(
                    connection(true, List.of(transaction()), List.of(foreignKey())),
                    request(), true);
            throw new AssertionError("Expected blocking pre-flight checks to fail");
        } catch (PreflightBlockedException expected) {
            assertEquals("PREFLIGHT_BLOCKED", expected.getErrorCode(), "blocking error code");
            assertEquals(409, expected.getHttpStatusHint(), "blocking HTTP status");
            assertContains(expected.getMessage(), "pid=42", "long transaction details");
            assertContains(expected.getMessage(), "public.orders",
                    "foreign key dependent table");
        }
    }

    private static void warnsAboutForeignKeysWithoutCutover() throws Exception {
        PreflightReport report = PreflightChecker.runChecks(
                connection(true, List.of(), List.of(foreignKey())), request(), false);

        assertEquals(true, report.passed(), "non-cutover result");
        assertEquals(1, report.warnings().size(), "foreign key warning count");
        assertContains(report.warnings().get(0), "verify the dependency",
                "foreign key warning guidance");
    }

    private static void rejectsMissingIdPrimaryKey() throws Exception {
        try {
            PreflightChecker.runChecks(connection(false, List.of(), List.of()), request(), false);
            throw new AssertionError("Expected missing id primary key to fail");
        } catch (PreflightBlockedException expected) {
            assertEquals("PREFLIGHT_BLOCKED", expected.getErrorCode(), "missing key error code");
            assertEquals(409, expected.getHttpStatusHint(), "missing key HTTP status");
            assertContains(expected.getMessage(), "PRIMARY KEY on id",
                    "missing primary key error");
        }
    }

    private static Connection connection(boolean hasIdPrimaryKey, List<Map<String, Object>> txRows,
                                         List<Map<String, Object>> foreignKeyRows) {
        InvocationHandler connectionHandler = (proxy, method, args) -> switch (method.getName()) {
            case "prepareStatement" -> preparedStatement((String) args[0], hasIdPrimaryKey,
                    txRows, foreignKeyRows);
            case "getCatalog" -> "shadowbase";
            default -> throw new UnsupportedOperationException(method.getName());
        };
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, connectionHandler);
    }

    private static PreparedStatement preparedStatement(String sql, boolean hasIdPrimaryKey,
                                                       List<Map<String, Object>> txRows,
                                                       List<Map<String, Object>> foreignKeyRows) {
        InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "setString" -> null;
            case "executeQuery" -> resultSet(rowsFor(sql, hasIdPrimaryKey, txRows,
                    foreignKeyRows));
            case "close" -> null;
            default -> throw new UnsupportedOperationException(method.getName());
        };
        return (PreparedStatement) Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                new Class<?>[]{PreparedStatement.class}, handler);
    }

    private static List<Map<String, Object>> rowsFor(String sql, boolean hasIdPrimaryKey,
                                                     List<Map<String, Object>> txRows,
                                                     List<Map<String, Object>> foreignKeyRows) {
        if (sql.contains("pg_class relation")) {
            return List.of(row("table_schema", "public", "table_name", "users"));
        }
        if (sql.contains("pg_constraint constraint_row")) {
            return List.of(row("exists", hasIdPrimaryKey));
        }
        if (sql.contains("pg_stat_activity")) {
            return txRows;
        }
        if (sql.contains("information_schema.table_constraints")) {
            return foreignKeyRows;
        }
        throw new AssertionError("Unexpected preflight SQL: " + sql);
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
                    case "getLong" -> ((Number) value(args[0])).longValue();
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
        return (ResultSet) Proxy.newProxyInstance(ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class}, handler);
    }

    private static Map<String, Object> transaction() {
        return row("pid", 42L, "usename", "migration_user", "state", "active",
                "transaction_age", "00:00:15");
    }

    private static Map<String, Object> foreignKey() {
        return row("referencing_schema", "public", "referencing_table", "orders",
                "constraint_name", "orders_user_id_fkey");
    }

    private static Map<String, Object> row(Object... values) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int index = 0; index < values.length; index += 2) {
            row.put((String) values[index], values[index + 1]);
        }
        return row;
    }

    private static MigrationRequest request() {
        return DdlParser.parse("ALTER TABLE public.users ADD COLUMN phone VARCHAR(20)");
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
}
