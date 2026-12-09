package com.shadowbase;

import com.shadowbase.exception.ShadowBaseException;
import com.shadowbase.metrics.MigrationMetrics;
import com.shadowbase.metrics.MigrationMetricsJsonExporter;
import com.shadowbase.migration.MigrationService.MigrationResult;
import com.shadowbase.migration.ThrottleController;
import com.shadowbase.parser.DdlParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Localhost-only HTTP control plane for migrations and process metrics. */
public final class MigrationHttpServer implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(MigrationHttpServer.class);
    private static final int MAX_REQUEST_BYTES = 16_384;

    private final HttpServer server;
    private final ExecutorService executor;
    private final MigrationAction migrationAction;
    private final ThrottleController throttleController;
    private final AtomicBoolean migrationActive = new AtomicBoolean();
    private final AtomicReference<MigrationMetrics> latestMetrics = new AtomicReference<>();

    public MigrationHttpServer(MigrationAction migrationAction, int port) throws IOException {
        this(migrationAction, new ThrottleController(), port);
    }

    public MigrationHttpServer(MigrationAction migrationAction,
                               ThrottleController throttleController, int port)
            throws IOException {
        this(migrationAction, throttleController, port, null);
    }

    public MigrationHttpServer(MigrationAction migrationAction,
                               ThrottleController throttleController, int port,
                               HttpHandler apiHandler) throws IOException {
        this(migrationAction, throttleController, port, apiHandler, null);
    }

    public MigrationHttpServer(MigrationAction migrationAction,
                               ThrottleController throttleController, int port,
                               HttpHandler apiHandler, HttpHandler rootHandler) throws IOException {
        this(migrationAction, throttleController, port, apiHandler, rootHandler,
                new InetSocketAddress("127.0.0.1", port));
    }

    public MigrationHttpServer(MigrationAction migrationAction,
                               ThrottleController throttleController, int port,
                               HttpHandler apiHandler, HttpHandler rootHandler,
                               InetSocketAddress bindAddress) throws IOException {
        this.migrationAction = Objects.requireNonNull(migrationAction,
                "migrationAction must not be null");
        this.throttleController = Objects.requireNonNull(throttleController,
                "throttleController must not be null");
        server = HttpServer.create(Objects.requireNonNull(bindAddress,
                "bindAddress must not be null"), 0);
        executor = Executors.newFixedThreadPool(4);
        server.setExecutor(executor);
        server.createContext("/", rootHandler == null
                ? this::handle
                : exchange -> {
                    if ("GET".equals(exchange.getRequestMethod())
                            && "/".equals(exchange.getRequestURI().getPath())) {
                        rootHandler.handle(exchange);
                    } else {
                        handle(exchange);
                    }
                });
        if (apiHandler != null) {
            server.createContext("/api/", apiHandler);
        }
    }

    public void start() {
        server.start();
        LOGGER.info("ShadowBase HTTP server listening on http://127.0.0.1:{}",
                server.getAddress().getPort());
    }

    public int getPort() {
        return server.getAddress().getPort();
    }

    public MigrationMetrics getLatestMetrics() {
        return latestMetrics.get();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        if ("GET".equals(method) && "/health".equals(path)) {
            respond(exchange, 200, "{\"status\":\"ok\"}");
            return;
        }
        if ("GET".equals(method)
                && ("/metrics".equals(path) || "/migrations/status".equals(path))) {
            MigrationMetrics metrics = latestMetrics.get();
            if (metrics == null) {
                respond(exchange, 200, "{\"migrationActive\":false,\"paused\":false,"
                        + "\"phase\":null}");
            } else {
                respond(exchange, 200, MigrationMetricsJsonExporter.toJson(
                        metrics, migrationActive.get(), throttleController.isPaused()));
            }
            return;
        }
        if ("POST".equals(method) && "/migrations/pause".equals(path)) {
            if (!migrationActive.get()) {
                respond(exchange, 409, "{\"error\":\"No migration is running\"}");
            } else {
                throttleController.pause();
                respond(exchange, 200, "{\"status\":\"paused\"}");
            }
            return;
        }
        if ("POST".equals(method) && "/migrations/resume".equals(path)) {
            if (!migrationActive.get()) {
                respond(exchange, 409, "{\"error\":\"No migration is running\"}");
            } else {
                throttleController.resume();
                respond(exchange, 200, "{\"status\":\"resumed\"}");
            }
            return;
        }
        if (!"POST".equals(method) || !"/migrations".equals(path)) {
            respond(exchange, 404, "{\"error\":\"Not found\"}");
            return;
        }

        byte[] requestBody;
        try (var input = exchange.getRequestBody()) {
            requestBody = input.readNBytes(MAX_REQUEST_BYTES + 1);
        }
        if (requestBody.length > MAX_REQUEST_BYTES) {
            respond(exchange, 413, "{\"error\":\"Request body is too large\"}");
            return;
        }

        String alterSql = new String(requestBody, StandardCharsets.UTF_8).trim();
        boolean acquiredMigrationSlot = false;
        try {
            DdlParser.parse(alterSql);
            if (!migrationActive.compareAndSet(false, true)) {
                respond(exchange, 409, "{\"error\":\"A migration is already running\"}");
                return;
            }
            acquiredMigrationSlot = true;
            MigrationMetrics metrics = new MigrationMetrics();
            latestMetrics.set(metrics);
            MigrationResult result = migrationAction.migrate(alterSql, metrics);
            respond(exchange, 200, "{\"status\":\"complete\",\"table\":"
                    + jsonString(result.tableName()) + ",\"shadowTable\":"
                    + jsonString(result.shadowTableName()) + ",\"rowsCopied\":"
                    + result.rowsCopied() + ",\"batches\":" + result.batches()
                    + ",\"consistent\":" + result.consistent() + ",\"elapsedMillis\":"
                    + result.elapsedMillis() + "}");
        } catch (ShadowBaseException failure) {
            respond(exchange, failure.getHttpStatusHint(), failure.toJson());
        } catch (IllegalArgumentException invalidRequest) {
            respond(exchange, 400, "{\"error\":" + jsonString(invalidRequest.getMessage()) + "}");
        } catch (SQLException failure) {
            LOGGER.error("Migration request failed", failure);
            respond(exchange, 500, "{\"error\":\"Migration failed; see server logs\"}");
        } catch (IllegalStateException failure) {
            LOGGER.error("Migration verification failed", failure);
            respond(exchange, 500, "{\"error\":\"Migration verification failed; see server logs\"}");
        } catch (InterruptedException interruption) {
            Thread.currentThread().interrupt();
            respond(exchange, 503, "{\"error\":\"Migration was interrupted\"}");
        } finally {
            if (acquiredMigrationSlot) {
                throttleController.resume();
                migrationActive.set(false);
            }
            exchange.close();
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] response = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, response.length);
        try (var output = exchange.getResponseBody()) {
            output.write(response);
        }
    }

    private static String jsonString(String value) {
        StringBuilder escaped = new StringBuilder("\"");
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (character < 0x20) {
                        escaped.append(String.format("\\u%04x", (int) character));
                    } else {
                        escaped.append(character);
                    }
                }
            }
        }
        return escaped.append('"').toString();
    }

    @FunctionalInterface
    public interface MigrationAction {
        MigrationResult migrate(String alterSql, MigrationMetrics metrics)
                throws SQLException, InterruptedException;
    }
}
