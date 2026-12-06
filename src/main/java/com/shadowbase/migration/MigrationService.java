package com.shadowbase.migration;

import com.shadowbase.audit.AuditLogRepository;
import com.shadowbase.config.DatabaseConfig;
import com.shadowbase.metrics.MigrationMetrics;
import com.shadowbase.metrics.MigrationPhase;
import com.shadowbase.model.MigrationRequest;
import com.shadowbase.parser.DdlParser;
import com.shadowbase.validation.PreflightChecker;
import com.shadowbase.validation.PreflightReport;
import com.shadowbase.verification.ConsistencyVerifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

/**
 * Orchestrates shadow provisioning, dual-write, backfill, verification, and optional cutover.
 */
public final class MigrationService {
    private static final Logger LOGGER = LoggerFactory.getLogger(MigrationService.class);
    private final DatabaseConfig databaseConfig;
    private final int batchSize;
    private final AuditLogRepository auditLogRepository;
    private final ThrottleController throttleController = new ThrottleController();

    public MigrationService(DatabaseConfig databaseConfig) {
        this(databaseConfig, Objects.requireNonNull(databaseConfig,
                "databaseConfig must not be null").getMigrationBatchSize(),
                new AuditLogRepository());
    }

    public MigrationService(DatabaseConfig databaseConfig, AuditLogRepository auditLogRepository) {
        this(databaseConfig, Objects.requireNonNull(databaseConfig,
                "databaseConfig must not be null").getMigrationBatchSize(), auditLogRepository);
    }

    public MigrationService(DatabaseConfig databaseConfig, int batchSize) {
        this(databaseConfig, batchSize, new AuditLogRepository());
    }

    public MigrationService(DatabaseConfig databaseConfig, int batchSize,
                            AuditLogRepository auditLogRepository) {
        this.databaseConfig = Objects.requireNonNull(databaseConfig,
                "databaseConfig must not be null");
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be a positive integer");
        }
        this.auditLogRepository = Objects.requireNonNull(auditLogRepository,
                "auditLogRepository must not be null");
        this.batchSize = batchSize;
    }

    public ThrottleController getThrottleController() {
        return throttleController;
    }

    public MigrationResult migrate(String alterSql) throws SQLException, InterruptedException {
        MigrationMetrics metrics = new MigrationMetrics();
        try {
            return migrate(alterSql, metrics);
        } finally {
            LOGGER.info("\n{}", metrics.formatSummaryReport());
        }
    }

    /**
     * Runs the four migration stages and leaves the verified shadow table ready for cutover.
     */
    public MigrationResult migrate(String alterSql, MigrationMetrics metrics)
            throws SQLException, InterruptedException {
        return migrate(alterSql, metrics, false);
    }

    /**
     * Runs all migration stages and promotes the verified shadow table in a transactional cutover.
     */
    public MigrationResult migrateWithCutover(String alterSql, MigrationMetrics metrics)
            throws SQLException, InterruptedException {
        return migrate(alterSql, metrics, true);
    }

    private MigrationResult migrate(String alterSql, MigrationMetrics metrics, boolean cutover)
            throws SQLException, InterruptedException {
        Objects.requireNonNull(metrics, "metrics must not be null");
        long startNanos = System.nanoTime();

        MigrationRequest request = DdlParser.parse(alterSql);
        PreflightReport preflightReport = PreflightChecker.runChecks(
                databaseConfig, request, cutover);
        if (!preflightReport.passed()) {
            throw new IllegalStateException("Pre-flight checks blocked migration of "
                    + request.tableName() + ": "
                    + String.join("; ", preflightReport.blockingIssues()));
        }

        long auditId;
        try (Connection connection = databaseConfig.getConnection()) {
            auditLogRepository.initializeAuditTable(connection);
            auditId = auditLogRepository.recordMigrationStart(connection, request);
        }

        MigrationResult result;
        try {
            metrics.transitionTo(MigrationPhase.PROVISIONING);
            try (Connection connection = databaseConfig.getConnection()) {
                new ShadowTableService().provision(connection, request);
                TriggerGeneratorService triggerGenerator = new TriggerGeneratorService();
                List<String> sharedColumns = triggerGenerator.getLiveTableColumns(connection, request);
                metrics.transitionTo(MigrationPhase.TRIGGER_SYNC);
                triggerGenerator.createDualWriteTriggers(connection, request, sharedColumns);
                metrics.transitionTo(MigrationPhase.BACKFILLING);
                BackfillWorker.BackfillProgress progress = new BackfillWorker(throttleController).backfill(
                        connection, request, sharedColumns, batchSize);
                metrics.addBackfilledRows(progress.totalRowsCopied());
                metrics.addProcessedBatches(progress.batchCount());
                metrics.transitionTo(MigrationPhase.VERIFYING);
                ConsistencyVerifier.VerificationResult verification =
                        new ConsistencyVerifier().inspect(
                                connection, request, sharedColumns, batchSize);
                metrics.addVerificationMismatches(verification.mismatchedRowIds().size());
                if (!verification.isConsistent()) {
                    throw new IllegalStateException(
                            "Data consistency verification failed: " + verification);
                }
                LOGGER.info("Data consistency verification passed for {} -> {}: "
                                + "liveRows={}, shadowRows={}",
                        request.tableName(), request.shadowTableName(),
                        verification.liveRowCount(), verification.shadowRowCount());
                if (cutover) {
                    new CutoverService().cutover(connection, request, metrics);
                }

                result = new MigrationResult(
                        request.tableName(), request.shadowTableName(),
                        progress.totalRowsCopied(), progress.batchCount(),
                        verification.isConsistent(),
                        (System.nanoTime() - startNanos) / 1_000_000,
                        request, preflightReport);
            }
        } catch (SQLException | InterruptedException | RuntimeException failure) {
            metrics.fail();
            try {
                recordAuditCompletion(auditId, metrics);
            } catch (SQLException auditFailure) {
                failure.addSuppressed(auditFailure);
            }
            throw failure;
        }
        metrics.complete();
        recordAuditCompletion(auditId, metrics);
        return result;
    }

    private void recordAuditCompletion(long auditId, MigrationMetrics metrics) throws SQLException {
        try (Connection connection = databaseConfig.getConnection()) {
            auditLogRepository.recordMigrationCompletion(connection, auditId, metrics);
        }
    }

    public record MigrationResult(String tableName, String shadowTableName, long rowsCopied,
                                  long batches, boolean consistent, long elapsedMillis,
                                  MigrationRequest request, PreflightReport preflightReport) {
        public MigrationResult(String tableName, String shadowTableName, long rowsCopied,
                               long batches, boolean consistent, long elapsedMillis) {
            this(tableName, shadowTableName, rowsCopied, batches, consistent, elapsedMillis,
                    null, null);
        }
    }
}
