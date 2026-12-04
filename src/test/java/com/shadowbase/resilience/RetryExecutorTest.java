package com.shadowbase.resilience;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

public final class RetryExecutorTest {
    private RetryExecutorTest() {
    }

    public static void main(String[] args) throws SQLException, InterruptedException {
        retriesTransientPostgresErrors();
        doesNotRetryNonTransientErrors();
        stopsAfterMaximumAttempts();
        System.out.println("RetryExecutorTest passed");
    }

    private static void retriesTransientPostgresErrors() throws SQLException, InterruptedException {
        AtomicInteger attempts = new AtomicInteger();
        String result = new RetryExecutor(4, 0).execute(() -> {
            if (attempts.incrementAndGet() < 3) {
                throw new SQLException("serialization failure", "40001");
            }
            return "complete";
        });

        assertEquals("complete", result, "task result");
        assertEquals(3, attempts.get(), "transient retry count");
    }

    private static void doesNotRetryNonTransientErrors() throws InterruptedException {
        AtomicInteger attempts = new AtomicInteger();
        try {
            new RetryExecutor(4, 0).execute(() -> {
                attempts.incrementAndGet();
                throw new SQLException("syntax error", "42601");
            });
            throw new AssertionError("Expected syntax error");
        } catch (SQLException failure) {
            assertEquals("42601", failure.getSQLState(), "SQLState");
            assertEquals(1, attempts.get(), "non-transient attempt count");
        }
    }

    private static void stopsAfterMaximumAttempts() throws InterruptedException {
        AtomicInteger attempts = new AtomicInteger();
        try {
            new RetryExecutor(3, 0).execute(() -> {
                attempts.incrementAndGet();
                throw new SQLException("deadlock", "40P01");
            });
            throw new AssertionError("Expected exhausted retries");
        } catch (SQLException failure) {
            assertEquals("40P01", failure.getSQLState(), "exhausted SQLState");
            assertEquals(3, attempts.get(), "maximum attempt count");
        }
    }

    private static void assertEquals(Object expected, Object actual, String description) {
        if (!expected.equals(actual)) {
            throw new AssertionError(description + ": expected <" + expected + "> but was <"
                    + actual + ">");
        }
    }
}
