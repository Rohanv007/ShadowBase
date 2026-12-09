package com.shadowbase.validation;

import com.shadowbase.config.DatabaseConfig;
import com.shadowbase.exception.PreflightBlockedException;
import com.shadowbase.model.MigrationRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Inspects PostgreSQL catalog state before a migration provisions its shadow table. */
public final class PreflightChecker {
    private static final Logger LOGGER = LoggerFactory.getLogger(PreflightChecker.class);

    private static final String RESOLVE_TABLE_SQL = """
            SELECT namespace.nspname AS table_schema, relation.relname AS table_name
            FROM pg_class relation
            JOIN pg_namespace namespace ON namespace.oid = relation.relnamespace
            WHERE relation.oid = to_regclass(?)
              AND relation.relkind IN ('r', 'p')
            """;

    private static final String PRIMARY_KEY_SQL = """
            SELECT EXISTS (
                SELECT 1
                FROM pg_constraint constraint_row
                JOIN pg_attribute column_row
                  ON column_row.attrelid = constraint_row.conrelid
                 AND column_row.attnum = constraint_row.conkey[1]
                WHERE constraint_row.conrelid = to_regclass(?)
                  AND constraint_row.contype = 'p'
                  AND constraint_row.convalidated
                  AND cardinality(constraint_row.conkey) = 1
                  AND column_row.attname = 'id'
            )
            """;

    private static final String LONG_TRANSACTION_SQL = """
            SELECT pid, usename, state, now() - xact_start AS transaction_age
            FROM pg_stat_activity
            WHERE datname = current_database()
              AND pid <> pg_backend_pid()
              AND state <> 'idle'
              AND xact_start IS NOT NULL
              AND xact_start < now() - interval '10 seconds'
            ORDER BY xact_start
            """;

    private static final String INBOUND_FOREIGN_KEY_SQL = """
            SELECT DISTINCT constraint_row.table_schema AS referencing_schema,
                   constraint_row.table_name AS referencing_table,
                   constraint_row.constraint_name
            FROM information_schema.table_constraints constraint_row
            JOIN information_schema.constraint_column_usage referenced_column
              ON referenced_column.constraint_catalog = constraint_row.constraint_catalog
             AND referenced_column.constraint_schema = constraint_row.constraint_schema
             AND referenced_column.constraint_name = constraint_row.constraint_name
            WHERE constraint_row.constraint_type = 'FOREIGN KEY'
              AND referenced_column.table_schema = ?
              AND referenced_column.table_name = ?
            ORDER BY constraint_row.table_schema, constraint_row.table_name,
                     constraint_row.constraint_name
            """;

    private PreflightChecker() {
    }

    /**
     * Opens a pooled connection and checks catalog safety for the requested migration.
     *
     * @param databaseConfig database connection settings
     * @param request validated migration request
     * @param willCutOver whether the migration will rename/promote the shadow table
     * @return the warnings and blocking issues found
     * @throws SQLException if PostgreSQL catalog inspection fails
     * @throws PreflightBlockedException if catalog state makes the migration unsafe
     */
    public static PreflightReport runChecks(DatabaseConfig databaseConfig,
                                            MigrationRequest request,
                                            boolean willCutOver) throws SQLException {
        Objects.requireNonNull(databaseConfig, "databaseConfig must not be null");
        try (Connection connection = databaseConfig.getConnection()) {
            return runChecks(connection, request, willCutOver);
        }
    }

    /**
     * Checks PostgreSQL catalog safety on an existing connection.
     *
     * @param connection open PostgreSQL connection
     * @param request validated migration request
     * @param willCutOver whether the migration will rename/promote the shadow table
     * @return the warnings and blocking issues found
     * @throws SQLException if PostgreSQL catalog inspection fails
     * @throws PreflightBlockedException if catalog state makes the migration unsafe
     */
    public static PreflightReport runChecks(Connection connection, MigrationRequest request,
                                            boolean willCutOver) throws SQLException {
        Objects.requireNonNull(connection, "connection must not be null");
        Objects.requireNonNull(request, "request must not be null");

        TableIdentity table = resolveTable(connection, request.tableName());
        if (!hasIdPrimaryKey(connection, request.tableName())) {
            throw new PreflightBlockedException("Pre-flight check failed: table "
                    + request.tableName()
                    + " must have an active single-column PRIMARY KEY on id for keyset pagination");
        }

        List<String> warnings = new ArrayList<>();
        List<String> blockingIssues = new ArrayList<>();
        inspectLongTransactions(connection, blockingIssues);
        inspectInboundForeignKeys(connection, table, willCutOver, warnings, blockingIssues);

        for (String warning : warnings) {
            LOGGER.warn("Pre-flight warning for {}: {}", request.tableName(), warning);
        }
        for (String blockingIssue : blockingIssues) {
            LOGGER.error("Pre-flight blocker for {}: {}", request.tableName(), blockingIssue);
        }

        if (!blockingIssues.isEmpty()) {
            throw new PreflightBlockedException("Pre-flight checks blocked migration of "
                    + request.tableName() + ": " + String.join("; ", blockingIssues));
        }
        return new PreflightReport(blockingIssues.isEmpty(), warnings, blockingIssues);
    }

    private static TableIdentity resolveTable(Connection connection, String tableName)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(RESOLVE_TABLE_SQL)) {
            statement.setString(1, tableName);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next()) {
                    throw new PreflightBlockedException(
                            "Pre-flight check failed: table " + tableName
                                    + " does not exist or is not a table in the current search path");
                }
                return new TableIdentity(results.getString("table_schema"),
                        results.getString("table_name"));
            }
        }
    }

    private static boolean hasIdPrimaryKey(Connection connection, String tableName)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(PRIMARY_KEY_SQL)) {
            statement.setString(1, tableName);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next()) {
                    throw new SQLException("Primary key catalog query returned no result");
                }
                return results.getBoolean(1);
            }
        }
    }

    private static void inspectLongTransactions(Connection connection, List<String> blockers)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(LONG_TRANSACTION_SQL);
             ResultSet results = statement.executeQuery()) {
            while (results.next()) {
                blockers.add("Long-running transaction on database " + connection.getCatalog()
                        + " (pid=" + results.getLong("pid")
                        + ", user=" + results.getString("usename")
                        + ", state=" + results.getString("state")
                        + ", age=" + results.getString("transaction_age")
                        + ") may queue migration locks");
            }
        }
    }

    private static void inspectInboundForeignKeys(Connection connection, TableIdentity table,
                                                  boolean willCutOver, List<String> warnings,
                                                  List<String> blockers) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(INBOUND_FOREIGN_KEY_SQL)) {
            statement.setString(1, table.schema());
            statement.setString(2, table.name());
            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    String dependency = "Inbound foreign key "
                            + results.getString("referencing_schema") + "."
                            + results.getString("referencing_table") + "."
                            + results.getString("constraint_name") + " references "
                            + table.schema() + "." + table.name();
                    if (willCutOver) {
                        blockers.add(dependency
                                + "; RENAME cutover is unsafe until foreign-key dependencies "
                                + "are explicitly handled");
                    } else {
                        warnings.add(dependency
                                + "; verify the dependency before a RENAME cutover");
                    }
                }
            }
        }
    }

    private record TableIdentity(String schema, String name) {
    }
}
