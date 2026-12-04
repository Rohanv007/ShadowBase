package com.shadowbase.resilience;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Retries tasks that fail with transient PostgreSQL locking or serialization errors.
 */
public final class RetryExecutor {
    private static final Logger LOGGER = LoggerFactory.getLogger(RetryExecutor.class);
    private static final Set<String> RETRYABLE_SQL_STATES =
            Set.of("40P01", "55P03", "40001");
    private static final double BACKOFF_MULTIPLIER = 2.0;
    private static final double JITTER_RANGE = 0.2;

    private final int maxAttempts;
    private final long initialBackoffMs;

    public RetryExecutor() {
        this(4, 100);
    }

    public RetryExecutor(int maxAttempts, long initialBackoffMs) {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }
        if (initialBackoffMs < 0) {
            throw new IllegalArgumentException("initialBackoffMs must not be negative");
        }
        this.maxAttempts = maxAttempts;
        this.initialBackoffMs = initialBackoffMs;
    }

    public <T> T execute(Callable<T> task) throws SQLException, InterruptedException {
        if (task == null) {
            throw new NullPointerException("task must not be null");
        }

        for (int attempt = 1; ; attempt++) {
            try {
                return task.call();
            } catch (Exception failure) {
                if (failure instanceof InterruptedException interruption) {
                    Thread.currentThread().interrupt();
                    throw interruption;
                }

                SQLException retryableFailure = findRetryableSQLException(failure);
                if (retryableFailure == null) {
                    if (failure instanceof SQLException sqlFailure) {
                        throw sqlFailure;
                    }
                    if (failure instanceof RuntimeException runtimeFailure) {
                        throw runtimeFailure;
                    }
                    throw new SQLException("Retry task failed", failure);
                }
                if (attempt >= maxAttempts) {
                    throw retryableFailure;
                }

                long delayMs = backoffWithJitter(attempt);
                LOGGER.warn("Retrying task after PostgreSQL SQLState {} "
                                + "(attempt {}/{}); backoff={} ms",
                        retryableFailure.getSQLState(), attempt, maxAttempts, delayMs);
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException interruption) {
                    Thread.currentThread().interrupt();
                    throw interruption;
                }
            }
        }
    }

    private long backoffWithJitter(int failedAttempt) {
        double exponentialDelay = initialBackoffMs
                * Math.pow(BACKOFF_MULTIPLIER, failedAttempt - 1);
        double jitterFactor = 1.0 + ThreadLocalRandom.current()
                .nextDouble(-JITTER_RANGE, JITTER_RANGE);
        double jitteredDelay = exponentialDelay * jitterFactor;
        if (jitteredDelay >= Long.MAX_VALUE) {
            return Long.MAX_VALUE;
        }
        return Math.max(0, Math.round(jitteredDelay));
    }

    private static SQLException findRetryableSQLException(Throwable failure) {
        ArrayDeque<Throwable> pending = new ArrayDeque<>();
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        pending.add(failure);
        while (!pending.isEmpty()) {
            Throwable current = pending.removeFirst();
            if (!visited.add(current)) {
                continue;
            }
            if (current instanceof SQLException sqlException) {
                String sqlState = sqlException.getSQLState();
                if (sqlState != null && RETRYABLE_SQL_STATES.contains(sqlState)) {
                    return sqlException;
                }
                if (sqlException.getNextException() != null) {
                    pending.addLast(sqlException.getNextException());
                }
            }
            if (current.getCause() != null) {
                pending.addLast(current.getCause());
            }
        }
        return null;
    }
}
