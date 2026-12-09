package com.shadowbase.api;

import com.shadowbase.MigrationHttpServer;
import com.shadowbase.audit.AuditLogRepository;
import com.shadowbase.config.DatabaseConfig;
import com.shadowbase.exception.ShadowBaseException;
import com.shadowbase.metrics.MigrationMetrics;
import com.shadowbase.migration.MigrationService;
import com.shadowbase.migration.ThrottleController;
import com.shadowbase.model.MigrationRequest;
import com.shadowbase.parser.DdlParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/** REST control-plane endpoints mounted alongside the migration HTTP API. */
public final class ShadowBaseHttpServer implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(ShadowBaseHttpServer.class);
    private static final int MAX_REQUEST_BYTES = 16_384;
    private static final int HISTORY_LIMIT = 20;

    private final MigrationHttpServer server;
    private final ConnectionHealthCheck connectionHealthCheck;
    private final MigrationHistoryProvider migrationHistoryProvider;
    private final AtomicReference<MigrationHttpServer> serverReference = new AtomicReference<>();
    private volatile long startedAtNanos;

    public ShadowBaseHttpServer(DatabaseConfig databaseConfig,
                                AuditLogRepository auditLogRepository,
                                MigrationService migrationService, int port) throws IOException {
        Objects.requireNonNull(migrationService, "migrationService must not be null");
        this.connectionHealthCheck = connectionHealthCheck(databaseConfig);
        this.migrationHistoryProvider = migrationHistoryProvider(
                databaseConfig, auditLogRepository);
        server = createServer(migrationService::migrate,
                migrationService.getThrottleController(), port);
    }

    public ShadowBaseHttpServer(ConnectionHealthCheck connectionHealthCheck,
                                MigrationHistoryProvider migrationHistoryProvider,
                                MigrationHttpServer.MigrationAction migrationAction,
                                ThrottleController throttleController, int port) throws IOException {
        this.connectionHealthCheck = Objects.requireNonNull(connectionHealthCheck,
                "connectionHealthCheck must not be null");
        this.migrationHistoryProvider = Objects.requireNonNull(migrationHistoryProvider,
                "migrationHistoryProvider must not be null");
        server = createServer(migrationAction, throttleController, port);
    }

    private MigrationHttpServer createServer(MigrationHttpServer.MigrationAction migrationAction,
                                             ThrottleController throttleController, int port)
            throws IOException {
        HttpHandler apiHandler = this::handleApiRequest;
        String bindAddress = System.getenv("HTTP_BIND_ADDRESS");
        if (bindAddress == null || bindAddress.isBlank()) {
            bindAddress = "127.0.0.1";
        }
        MigrationHttpServer migrationServer = new MigrationHttpServer(
                migrationAction, throttleController, port, apiHandler,
                this::handleDashboardRequest,
                new InetSocketAddress(bindAddress.trim(), port));
        serverReference.set(migrationServer);
        return migrationServer;
    }

    private void handleDashboardRequest(HttpExchange exchange) throws IOException {
        try {
            try (InputStream dashboard = ShadowBaseHttpServer.class
                    .getResourceAsStream("/web/dashboard.html")) {
                if (dashboard == null) {
                    LOGGER.error("Dashboard resource /web/dashboard.html was not found");
                    respond(exchange, 500, "{\"error\":\"Dashboard is unavailable\"}");
                    return;
                }
                byte[] response = dashboard.readAllBytes();
                exchange.getResponseHeaders().set("Content-Type",
                        "text/html; charset=UTF-8");
                exchange.sendResponseHeaders(200, response.length);
                try (var output = exchange.getResponseBody()) {
                    output.write(response);
                }
            }
        } finally {
            exchange.close();
        }
    }

    public void start() {
        startedAtNanos = System.nanoTime();
        server.start();
    }

    public int getPort() {
        return server.getPort();
    }

    @Override
    public void close() {
        server.close();
    }

    private void handleApiRequest(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if ("/api/health".equals(path) && "GET".equals(method)) {
                handleHealth(exchange);
            } else if ("/api/metrics".equals(path) && "GET".equals(method)) {
                handleMetrics(exchange);
            } else if ("/api/history".equals(path) && "GET".equals(method)) {
                handleHistory(exchange);
            } else if ("/api/validate".equals(path) && "POST".equals(method)) {
                handleValidation(exchange);
            } else if (List.of("/api/health", "/api/metrics", "/api/history",
                    "/api/validate").contains(path)) {
                respond(exchange, 405, "{\"error\":\"Method not allowed\"}");
            } else {
                respond(exchange, 404, "{\"error\":\"Not found\"}");
            }
        } catch (ShadowBaseException failure) {
            respond(exchange, failure.getHttpStatusHint(), failure.toJson());
        } finally {
            exchange.close();
        }
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        long uptimeMillis = startedAtNanos == 0 ? 0
                : (System.nanoTime() - startedAtNanos) / 1_000_000;
        try {
            boolean connected = connectionHealthCheck.testConnection();
            int status = connected ? 200 : 503;
            respond(exchange, status, "{\"status\":\""
                    + (connected ? "ok" : "unavailable")
                    + "\",\"database\":\"" + (connected ? "connected" : "disconnected")
                    + "\",\"uptimeMillis\":" + uptimeMillis + "}");
        } catch (SQLException failure) {
            LOGGER.error("Database health check failed", failure);
            respond(exchange, 503, "{\"status\":\"unavailable\","
                    + "\"database\":\"disconnected\",\"uptimeMillis\":"
                    + uptimeMillis + "}");
        }
    }

    private void handleMetrics(HttpExchange exchange) throws IOException {
        MigrationHttpServer migrationServer = serverReference.get();
        MigrationMetrics metrics = migrationServer == null
                ? null : migrationServer.getLatestMetrics();
        if (metrics == null) {
            respond(exchange, 200, "{\"phase\":null,\"rowsBackfilled\":0,"
                    + "\"batchesProcessed\":0,\"cutoverLockDurationMs\":0}");
            return;
        }
        respond(exchange, 200, "{\"phase\":" + jsonString(metrics.getCurrentPhase().name())
                + ",\"rowsBackfilled\":" + metrics.getRowsBackfilled()
                + ",\"batchesProcessed\":" + metrics.getBatchesProcessed()
                + ",\"cutoverLockDurationMs\":" + metrics.getCutoverLockDurationMs() + "}");
    }

    private void handleHistory(HttpExchange exchange) throws IOException {
        try {
            List<AuditLogRepository.MigrationAuditRecord> migrations =
                    migrationHistoryProvider.fetchRecent(HISTORY_LIMIT);
            StringBuilder body = new StringBuilder("{\"migrations\":[");
            for (int index = 0; index < migrations.size(); index++) {
                if (index > 0) {
                    body.append(',');
                }
                appendMigrationRecord(body, migrations.get(index));
            }
            respond(exchange, 200, body.append("]}").toString());
        } catch (SQLException failure) {
            LOGGER.error("Could not fetch migration history", failure);
            respond(exchange, 500, "{\"error\":\"Could not fetch migration history\"}");
        }
    }

    private static ConnectionHealthCheck connectionHealthCheck(DatabaseConfig databaseConfig) {
        Objects.requireNonNull(databaseConfig, "databaseConfig must not be null");
        return databaseConfig::testConnection;
    }

    private static MigrationHistoryProvider migrationHistoryProvider(
            DatabaseConfig databaseConfig, AuditLogRepository auditLogRepository) {
        Objects.requireNonNull(databaseConfig, "databaseConfig must not be null");
        Objects.requireNonNull(auditLogRepository, "auditLogRepository must not be null");
        return limit -> {
            try (Connection connection = databaseConfig.getConnection()) {
                auditLogRepository.initializeAuditTable(connection);
                return auditLogRepository.fetchRecentMigrations(connection, limit);
            }
        };
    }

    private void handleValidation(HttpExchange exchange) throws IOException {
        byte[] requestBody;
        try (var input = exchange.getRequestBody()) {
            requestBody = input.readNBytes(MAX_REQUEST_BYTES + 1);
        }
        if (requestBody.length > MAX_REQUEST_BYTES) {
            respond(exchange, 413, "{\"error\":\"Request body is too large\"}");
            return;
        }

        try {
            String alterSql = new String(requestBody, StandardCharsets.UTF_8);
            MigrationRequest request = DdlParser.parse(alterSql);
            respond(exchange, 200, migrationRequestJson(request));
        } catch (IllegalArgumentException invalidDdl) {
            respond(exchange, 400, "{\"error\":" + jsonString(invalidDdl.getMessage()) + "}");
        }
    }

    private static String migrationRequestJson(MigrationRequest request) {
        return "{\"tableName\":" + jsonString(request.tableName())
                + ",\"shadowTableName\":" + jsonString(request.shadowTableName())
                + ",\"alterClause\":" + jsonString(request.alterClause())
                + ",\"rawSql\":" + jsonString(request.rawSql())
                + ",\"droppedColumns\":" + jsonArray(request.droppedColumns())
                + ",\"columnMappings\":" + jsonMap(request.columnMappings()) + "}";
    }

    private static void appendMigrationRecord(StringBuilder json,
            AuditLogRepository.MigrationAuditRecord migration) {
        json.append("{\"id\":").append(migration.id())
                .append(",\"tableName\":").append(jsonString(migration.tableName()))
                .append(",\"alterDdl\":").append(jsonString(migration.alterDdl()))
                .append(",\"status\":").append(jsonString(migration.status()))
                .append(",\"rowsBackfilled\":").append(migration.rowsBackfilled())
                .append(",\"cutoverLockMs\":").append(migration.cutoverLockMs())
                .append(",\"startedAt\":").append(jsonTimestamp(migration.startedAt()))
                .append(",\"completedAt\":").append(jsonTimestamp(migration.completedAt()))
                .append('}');
    }

    private static String jsonTimestamp(Timestamp timestamp) {
        return timestamp == null ? "null" : jsonString(timestamp.toInstant().toString());
    }

    private static String jsonArray(List<String> values) {
        StringBuilder json = new StringBuilder("[");
        for (int index = 0; index < values.size(); index++) {
            if (index > 0) {
                json.append(',');
            }
            json.append(jsonString(values.get(index)));
        }
        return json.append(']').toString();
    }

    private static String jsonMap(Map<String, String> values) {
        StringBuilder json = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            if (!first) {
                json.append(',');
            }
            first = false;
            json.append(jsonString(entry.getKey())).append(':')
                    .append(jsonString(entry.getValue()));
        }
        return json.append('}').toString();
    }

    private static String jsonString(String value) {
        if (value == null) {
            return "null";
        }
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

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] response = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, response.length);
        try (var output = exchange.getResponseBody()) {
            output.write(response);
        }
    }

    @FunctionalInterface
    public interface ConnectionHealthCheck {
        boolean testConnection() throws SQLException;
    }

    @FunctionalInterface
    public interface MigrationHistoryProvider {
        List<AuditLogRepository.MigrationAuditRecord> fetchRecent(int limit) throws SQLException;
    }
}
