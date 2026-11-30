package com.shadowbase;

import com.shadowbase.migration.MigrationService.MigrationResult;
import com.shadowbase.migration.ThrottleController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class MigrationHttpServerTest {
    private MigrationHttpServerTest() {
    }

    public static void main(String[] args) throws Exception {
        AtomicReference<String> submittedSql = new AtomicReference<>();
        CountDownLatch migrationStarted = new CountDownLatch(1);
        CountDownLatch finishMigration = new CountDownLatch(1);
        ThrottleController throttleController = new ThrottleController();
        MigrationResult result = new MigrationResult("users", "_shadow_users",
                12, 3, true, 48);
        try (MigrationHttpServer server = new MigrationHttpServer((sql, metrics) -> {
            submittedSql.set(sql);
            metrics.transitionTo(com.shadowbase.metrics.MigrationPhase.BACKFILLING);
            metrics.addBackfilledRows(12);
            metrics.addProcessedBatches(3);
            migrationStarted.countDown();
            if (!finishMigration.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Test migration was not released");
            }
            metrics.complete();
            return result;
        }, throttleController, 0)) {
            server.start();
            HttpClient client = HttpClient.newHttpClient();
            String baseUrl = "http://127.0.0.1:" + server.getPort();

            HttpResponse<String> health = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/health"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode(), "health response status");
            assertContains(health.body(), "\"status\":\"ok\"", "health response body");

            String validSql = "ALTER TABLE users ADD COLUMN phone VARCHAR(20)";
            var migrationFuture = client.sendAsync(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/migrations"))
                    .header("Content-Type", "text/plain")
                    .POST(HttpRequest.BodyPublishers.ofString(validSql)).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (!migrationStarted.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Migration action did not start");
            }

            HttpResponse<String> status = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/migrations/status"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, status.statusCode(), "migration status response status");
            assertContains(status.body(), "\"migrationActive\":true", "active status");
            assertContains(status.body(), "\"phase\":\"BACKFILLING\"", "status phase");
            assertContains(status.body(), "\"rowsBackfilled\":12", "status backfill count");

            HttpResponse<String> duplicateMigration = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/migrations"))
                    .POST(HttpRequest.BodyPublishers.ofString(validSql)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(409, duplicateMigration.statusCode(), "concurrent migration status");

            HttpResponse<String> pause = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/migrations/pause"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, pause.statusCode(), "pause response status");
            if (!throttleController.isPaused()) {
                throw new AssertionError("Pause endpoint did not pause the throttle controller");
            }
            HttpResponse<String> metrics = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/metrics"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertContains(metrics.body(), "\"paused\":true", "paused metrics");

            HttpResponse<String> resume = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/migrations/resume"))
                    .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resume.statusCode(), "resume response status");
            if (throttleController.isPaused()) {
                throw new AssertionError("Resume endpoint did not resume the throttle controller");
            }
            finishMigration.countDown();
            HttpResponse<String> migration = migrationFuture.get(5, TimeUnit.SECONDS);
            assertEquals(200, migration.statusCode(), "migration response status");
            assertEquals(validSql, submittedSql.get(), "migration SQL passed to service");
            assertContains(migration.body(), "\"consistent\":true", "migration response body");
            HttpResponse<String> completedMetrics = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/metrics"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertContains(completedMetrics.body(), "\"migrationActive\":false",
                    "completed migration metrics");
            assertContains(completedMetrics.body(), "\"phase\":\"COMPLETED\"",
                    "completed migration phase");

            HttpResponse<String> rejected = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/migrations"))
                    .POST(HttpRequest.BodyPublishers.ofString("DROP TABLE users")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, rejected.statusCode(), "invalid DDL response status");
            assertEquals(validSql, submittedSql.get(), "invalid DDL must not reach migration service");

            String oversizedBody = "x".repeat(16_385);
            HttpResponse<String> oversized = client.send(HttpRequest.newBuilder(
                            URI.create(baseUrl + "/migrations"))
                    .POST(HttpRequest.BodyPublishers.ofString(
                            oversizedBody, StandardCharsets.UTF_8)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(413, oversized.statusCode(), "oversized request response status");
        }
        System.out.println("MigrationHttpServerTest passed");
    }

    private static void assertContains(String actual, String expected, String description) {
        if (!actual.contains(expected)) {
            throw new AssertionError(description + ": expected <" + expected + "> in <" + actual + ">");
        }
    }

    private static void assertEquals(Object expected, Object actual, String description) {
        if (!expected.equals(actual)) {
            throw new AssertionError(description + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }
}
