package com.shadowbase.migration;

import com.shadowbase.model.MigrationRequest;
import com.shadowbase.parser.DdlParser;
import com.shadowbase.resilience.RetryExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Implements stage three by copying existing rows in bounded, keyset-paginated batches.
 */
public final class BackfillWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger(BackfillWorker.class);
    private static final long INITIAL_LAST_PROCESSED_ID = Long.MIN_VALUE;
    private static final long TARGET_BATCH_LATENCY_MS = 500;
    private final ThrottleController throttleController;
    private final RetryExecutor retryExecutor;

    public BackfillWorker() {
        this(new ThrottleController(), new RetryExecutor());
    }

    public BackfillWorker(ThrottleController throttleController) {
        this(throttleController, new RetryExecutor());
    }

    public BackfillWorker(ThrottleController throttleController, RetryExecutor retryExecutor) {
        this.throttleController = Objects.requireNonNull(throttleController,
                "throttleController must not be null");
        this.retryExecutor = Objects.requireNonNull(retryExecutor,
                "retryExecutor must not be null");
    }

    public ThrottleController getThrottleController() {
        return throttleController;
    }

    /**
     * Copies rows after the last processed primary key while respecting throttle and pause controls.
     *
     * @return the last key and aggregate copy/batch counts
     */
    public BackfillProgress backfill(Connection connection, MigrationRequest request,
                                     List<String> sharedColumnNames, int batchSize)
            throws SQLException, InterruptedException {
        Objects.requireNonNull(connection, "connection must not be null");
        MigrationRequest validatedRequest = validateRequest(request);
        List<String> columns = validateColumns(sharedColumnNames);
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be a positive integer");
        }

        List<String> shadowColumns = columns.stream()
                .map(column -> validatedRequest.columnMappings().getOrDefault(column, column))
                .toList();
        String targetColumnList = shadowColumns.stream().map(BackfillWorker::quoteIdentifier)
                .reduce((left, right) -> left + ", " + right).orElseThrow();
        String sourceColumnList = columns.stream().map(BackfillWorker::quoteIdentifier)
                .reduce((left, right) -> left + ", " + right).orElseThrow();
        String id = quoteIdentifier("id");
        String pageSql = "SELECT " + id + " FROM " + validatedRequest.tableName()
                + " WHERE " + id + " > ? ORDER BY " + id + " ASC LIMIT ?";
        String insertSql = "INSERT INTO " + validatedRequest.shadowTableName()
                + " (" + targetColumnList + ") SELECT " + sourceColumnList + " FROM "
                + validatedRequest.tableName() + " WHERE " + id + " > ? ORDER BY "
                + id + " ASC LIMIT ? ON CONFLICT (" + id + ") DO NOTHING";

        Long lastProcessedId = null;
        long totalRowsCopied = 0;
        long batchCount = 0;

        while (true) {
            throttleController.waitIfPaused();
            if (batchCount > 0) {
                try {
                    Thread.sleep(throttleController.getSleepDelayMs());
                } catch (InterruptedException interruption) {
                    Thread.currentThread().interrupt();
                    throw interruption;
                }
                throttleController.waitIfPaused();
            }

            long afterId = lastProcessedId == null
                    ? INITIAL_LAST_PROCESSED_ID : lastProcessedId;
            int currentBatchSize = Math.min(batchSize, throttleController.getCurrentBatchSize());
            long batchStartNanos = System.nanoTime();
            int batchRows = 0;
            long batchLastId = afterId;
            List<Long> pageIds = retryExecutor.execute(() -> {
                List<Long> ids = new ArrayList<>();
                try (PreparedStatement pageStatement = connection.prepareStatement(pageSql)) {
                    pageStatement.setLong(1, afterId);
                    pageStatement.setInt(2, currentBatchSize);
                    try (ResultSet results = pageStatement.executeQuery()) {
                        while (results.next()) {
                            ids.add(results.getLong(1));
                        }
                    }
                }
                return ids;
            });
            batchRows = pageIds.size();
            if (batchRows > 0) {
                batchLastId = pageIds.get(batchRows - 1);
            }

            if (batchRows == 0) {
                LOGGER.info("Backfill complete for {} -> {}: lastProcessedId={}, "
                                + "totalRowsCopied={}, batches={}",
                        validatedRequest.tableName(), validatedRequest.shadowTableName(),
                        lastProcessedId, totalRowsCopied, batchCount);
                return new BackfillProgress(lastProcessedId, totalRowsCopied, batchCount);
            }

            int copiedRows;
            copiedRows = retryExecutor.execute(() -> {
                try (PreparedStatement insertStatement = connection.prepareStatement(insertSql)) {
                    insertStatement.setLong(1, afterId);
                    insertStatement.setInt(2, currentBatchSize);
                    return insertStatement.executeUpdate();
                }
            });

            long batchDurationMs = (System.nanoTime() - batchStartNanos) / 1_000_000;
            throttleController.adjustForLatency(batchDurationMs, TARGET_BATCH_LATENCY_MS);
            lastProcessedId = batchLastId;
            totalRowsCopied += copiedRows;
            batchCount++;
            LOGGER.info("Backfill batch {} for {} -> {}: processed={}, copied={}, "
                            + "totalRowsCopied={}, lastProcessedId={}",
                    batchCount, validatedRequest.tableName(), validatedRequest.shadowTableName(),
                    batchRows, copiedRows, totalRowsCopied, lastProcessedId);
        }
    }

    private static List<String> validateColumns(List<String> sharedColumnNames) {
        Objects.requireNonNull(sharedColumnNames, "sharedColumnNames must not be null");
        Set<String> seen = new HashSet<>();
        List<String> columns = new ArrayList<>();
        for (String column : sharedColumnNames) {
            if (column == null || column.isBlank()) {
                throw new IllegalArgumentException("Shared column names must not be null or blank");
            }
            if (!seen.add(column)) {
                throw new IllegalArgumentException("Duplicate shared column: " + column);
            }
            columns.add(column);
        }
        if (!seen.contains("id")) {
            throw new IllegalArgumentException("The shared columns must include the primary key id");
        }
        return List.copyOf(columns);
    }

    private static MigrationRequest validateRequest(MigrationRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        MigrationRequest parsedRequest = DdlParser.parse(request.rawSql());
        if (!parsedRequest.equals(request)) {
            throw new IllegalArgumentException("MigrationRequest fields must match its parsed SQL");
        }
        return parsedRequest;
    }

    private static String quoteIdentifier(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    public record BackfillProgress(Long lastProcessedId, long totalRowsCopied, long batchCount) {
    }
}
