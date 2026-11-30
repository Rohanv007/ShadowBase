package com.shadowbase.metrics;

/**
 * Lifecycle phases of a zero-downtime schema migration.
 *
 * <p>The operational stages progress from provisioning through synchronization,
 * backfill, verification, and cutover before reaching a terminal state.</p>
 */
public enum MigrationPhase {
    PROVISIONING,
    TRIGGER_SYNC,
    BACKFILLING,
    VERIFYING,
    CUTOVER,
    COMPLETED,
    ROLLED_BACK,
    FAILED
}
