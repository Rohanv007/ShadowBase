package com.shadowbase.api;

import com.shadowbase.audit.AuditLogRepository;
import com.shadowbase.exception.CutoverTimeoutException;
import com.shadowbase.exception.PreflightBlockedException;
import com.shadowbase.migration.MigrationService.MigrationResult;
import com.shadowbase.migration.ThrottleController;
import com.shadowbase.metrics.MigrationPhase;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ShadowBaseHttpServerTest {
    private ShadowBaseHttpServerTest() {
    }

    public static void main(String[] args) throws Exception {
        AtomicBoolean databaseAvailable = new AtomicBoolean(true);
        String sql = "ALTER TABLE users ADD COLUMN phone VARCHAR(20)";
        var migration = new AuditLogRepository.MigrationAuditRecord(
                7, "users", sql, "COMPLETED", 12, 4,
                Timestamp.from(Instant.parse("2026-01-01T10:00:00Z")),
                Timestamp.from(Instant.parse("2026-01-01T10:01:00Z")));
        try (ShadowBaseHttpServer server = new ShadowBaseHttpServer(
                databaseAvailable::get,
                limit -> {
                    assertEquals(20, limit, "history limit");
                    return List.of(migration);
                },
                (alterSql, metrics) -> {
                    if (alterSql.contains("preflight_blocked")) {
                        throw new PreflightBlockedException(
                                "Pre-flight checks blocked this migration");
                    }
                    if (alterSql.contains("cutover_timeout")) {
                        throw new CutoverTimeoutException(
                                "Cutover timed out and rolled back safely",
                                new SQLException("lock timed out", "55P03"));
                    }
                    metrics.transitionTo(MigrationPhase.BACKFILLING);
                    metrics.addBackfilledRows(12);
                    metrics.addProcessedBatches(3);
                    metrics.complete();
                    return new MigrationResult("users", "_shadow_users",
                            12, 3, true, 30);
                }, new ThrottleController(), 0)) {
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            String baseUrl = "http://127.0.0.1:" + server.getPort();

            HttpResponse<String> dashboard = get(client, baseUrl + "/");
            assertEquals(200, dashboard.statusCode(), "dashboard response status");
            assertEquals("text/html; charset=UTF-8",
                    dashboard.headers().firstValue("Content-Type").orElse(""),
                    "dashboard content type");
            assertContains(dashboard.body(), "DDL Pre-Flight Validator",
                    "dashboard validator");

            HttpResponse<String> health = get(client, baseUrl + "/api/health");
            assertEquals(200, health.statusCode(), "healthy response status");
            assertContains(health.body(), "\"database\":\"connected\"", "health database status");
            assertContains(health.body(), "\"uptimeMillis\":", "health uptime");

            databaseAvailable.set(false);
            health = get(client, baseUrl + "/api/health");
            assertEquals(503, health.statusCode(), "unhealthy response status");
            assertContains(health.body(), "\"status\":\"unavailable\"", "unhealthy status");
            databaseAvailable.set(true);

            HttpResponse<String> history = get(client, baseUrl + "/api/history");
            assertEquals(200, history.statusCode(), "history status");
            assertContains(history.body(), "\"tableName\":\"users\"", "history table");
            assertContains(history.body(), "\"cutoverLockMs\":4", "history cutover duration");

            HttpResponse<String> valid = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/api/validate"))
                    .POST(HttpRequest.BodyPublishers.ofString(sql)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, valid.statusCode(), "valid DDL response status");
            assertContains(valid.body(), "\"tableName\":\"users\"", "parsed table name");
            assertContains(valid.body(), "\"shadowTableName\":\"_shadow_users\"",
                    "parsed shadow table");

            HttpResponse<String> invalid = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/api/validate"))
                    .POST(HttpRequest.BodyPublishers.ofString("DROP TABLE users")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, invalid.statusCode(), "invalid DDL response status");
            assertContains(invalid.body(), "\"errorCode\":\"UNSAFE_DDL\"",
                    "validation error code");
            assertContains(invalid.body(), "\"message\":", "validation error message");

            HttpResponse<String> migrationResponse = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/migrations"))
                    .POST(HttpRequest.BodyPublishers.ofString(sql)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, migrationResponse.statusCode(), "legacy migration response status");
            HttpResponse<String> metrics = get(client, baseUrl + "/api/metrics");
            assertEquals(200, metrics.statusCode(), "metrics response status");
            assertContains(metrics.body(), "\"phase\":\"COMPLETED\"", "metrics phase");
            assertContains(metrics.body(), "\"rowsBackfilled\":12", "metrics rows");
            assertContains(metrics.body(), "\"batchesProcessed\":3", "metrics batches");

            HttpResponse<String> blocked = post(client, baseUrl + "/migrations",
                    "ALTER TABLE preflight_blocked ADD COLUMN phone VARCHAR(20)");
            assertEquals(409, blocked.statusCode(), "pre-flight HTTP status");
            assertContains(blocked.body(), "\"errorCode\":\"PREFLIGHT_BLOCKED\"",
                    "pre-flight error code");

            HttpResponse<String> timedOut = post(client, baseUrl + "/migrations",
                    "ALTER TABLE cutover_timeout ADD COLUMN phone VARCHAR(20)");
            assertEquals(504, timedOut.statusCode(), "cutover timeout HTTP status");
            assertContains(timedOut.body(), "\"errorCode\":\"CUTOVER_TIMEOUT\"",
                    "cutover timeout error code");

            HttpResponse<String> wrongMethod = get(client, baseUrl + "/api/validate");
            assertEquals(405, wrongMethod.statusCode(), "wrong method response status");
        }
        System.out.println("ShadowBaseHttpServerTest passed");
    }

    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(HttpClient client, String url, String body)
            throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url))
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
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
