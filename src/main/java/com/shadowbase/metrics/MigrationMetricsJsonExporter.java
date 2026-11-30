package com.shadowbase.metrics;

import java.util.Locale;
import java.util.Objects;

/** Serializes a consistent-shape JSON snapshot of migration metrics without external dependencies. */
public final class MigrationMetricsJsonExporter {
    private MigrationMetricsJsonExporter() {
    }

    public static String toJson(MigrationMetrics metrics, boolean migrationActive,
                                boolean paused) {
        Objects.requireNonNull(metrics, "metrics must not be null");
        return "{"
                + "\"migrationActive\":" + migrationActive + ","
                + "\"paused\":" + paused + ","
                + "\"phase\":\"" + metrics.getCurrentPhase().name() + "\","
                + "\"startedAt\":\"" + metrics.getStartedAt() + "\","
                + "\"endedAt\":" + (metrics.getEndedAt() == null
                        ? "null" : "\"" + metrics.getEndedAt() + "\"") + ","
                + "\"durationMillis\":" + metrics.getTotalDurationMillis() + ","
                + "\"rowsBackfilled\":" + metrics.getRowsBackfilled() + ","
                + "\"batchesProcessed\":" + metrics.getBatchesProcessed() + ","
                + "\"backfillRowsPerSecond\":"
                + String.format(Locale.ROOT, "%.3f", metrics.getBackfillRowsPerSecond()) + ","
                + "\"verificationMismatches\":" + metrics.getVerificationMismatches() + ","
                + "\"simulatedInserts\":" + metrics.getSimulatedInserts() + ","
                + "\"simulatedUpdates\":" + metrics.getSimulatedUpdates() + ","
                + "\"failedSimulatedWrites\":" + metrics.getFailedSimulatedWrites() + ","
                + "\"cutoverLockDurationMillis\":" + metrics.getCutoverLockDurationMs()
                + "}";
    }
}
