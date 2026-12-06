package com.shadowbase.report;

import com.shadowbase.metrics.MigrationMetrics;
import com.shadowbase.model.MigrationRequest;
import com.shadowbase.validation.PreflightReport;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Writes timestamped JSON and Markdown summaries for completed migrations. */
public final class ReportExporter {
    private static final DateTimeFormatter FILE_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss.SSS'Z'", Locale.ROOT)
                    .withZone(ZoneOffset.UTC);

    private ReportExporter() {
    }

    public static Path exportJsonReport(Path outputDir, MigrationRequest request,
                                        MigrationMetrics metrics) throws IOException {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(metrics, "metrics must not be null");
        Instant generatedAt = Instant.now();
        String report = "{\n"
                + "  \"generatedAt\": " + jsonString(generatedAt.toString()) + ",\n"
                + "  \"targetTableName\": " + jsonString(request.tableName()) + ",\n"
                + "  \"sqlDdlAlteration\": " + jsonString(request.rawSql()) + ",\n"
                + "  \"finalPhaseStatus\": " + jsonString(metrics.getCurrentPhase().name()) + ",\n"
                + "  \"totalRowsBackfilled\": " + metrics.getRowsBackfilled() + ",\n"
                + "  \"throughputRowsPerSecond\": "
                + String.format(Locale.ROOT, "%.3f", metrics.getBackfillRowsPerSecond()) + ",\n"
                + "  \"verificationMismatches\": "
                + metrics.getVerificationMismatches() + ",\n"
                + "  \"cutoverLockDurationMillis\": "
                + metrics.getCutoverLockDurationMs() + "\n"
                + "}\n";
        return writeTimestampedReport(outputDir, "json", generatedAt, report);
    }

    public static Path exportMarkdownReport(Path outputDir, MigrationRequest request,
                                            MigrationMetrics metrics, PreflightReport preflight)
            throws IOException {
        Objects.requireNonNull(request, "request must not be null");
        Objects.requireNonNull(metrics, "metrics must not be null");
        Objects.requireNonNull(preflight, "preflight must not be null");
        Instant generatedAt = Instant.now();
        StringBuilder report = new StringBuilder("# Migration Benchmark Report\n\n")
                .append("| Metric | Result |\n")
                .append("| --- | --- |\n")
                .append("| Generated at | ").append(generatedAt).append(" |\n")
                .append("| Target table | ").append(markdownCell(request.tableName())).append(" |\n")
                .append("| SQL DDL alteration | ")
                .append(markdownCell(request.rawSql())).append(" |\n")
                .append("| Final phase status | ")
                .append(markdownCell(metrics.getCurrentPhase().name())).append(" |\n")
                .append("| Total rows backfilled | ").append(metrics.getRowsBackfilled())
                .append(" |\n")
                .append("| Throughput (rows/sec) | ")
                .append(String.format(Locale.ROOT, "%.3f", metrics.getBackfillRowsPerSecond()))
                .append(" |\n")
                .append("| Verification mismatches | ")
                .append(metrics.getVerificationMismatches()).append(" |\n")
                .append("| Cutover lock duration (ms) | ")
                .append(metrics.getCutoverLockDurationMs()).append(" |\n")
                .append("| Preflight | ").append(preflight.passed() ? "Passed" : "Blocked")
                .append(" |\n");

        appendReportList(report, "Preflight warnings", preflight.warnings());
        appendReportList(report, "Preflight blocking issues", preflight.blockingIssues());
        return writeTimestampedReport(outputDir, "md", generatedAt, report.toString());
    }

    private static Path writeTimestampedReport(Path outputDir, String extension,
                                               Instant generatedAt, String content)
            throws IOException {
        Objects.requireNonNull(outputDir, "outputDir must not be null");
        Files.createDirectories(outputDir);
        String baseName = "migration-benchmark-" + FILE_TIMESTAMP.format(generatedAt);
        for (int suffix = 0; ; suffix++) {
            String fileName = baseName + (suffix == 0 ? "" : "-" + suffix) + "." + extension;
            Path reportPath = outputDir.resolve(fileName);
            OpenOption[] options = {StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE};
            try {
                return Files.writeString(reportPath, content, StandardCharsets.UTF_8, options);
            } catch (FileAlreadyExistsException collision) {
                // Preserve both reports if multiple runs share the same timestamp.
            }
        }
    }

    private static void appendReportList(StringBuilder report, String heading, List<String> values) {
        report.append("\n## ").append(heading).append('\n');
        if (values.isEmpty()) {
            report.append("\nNone.\n");
            return;
        }
        report.append('\n');
        for (String value : values) {
            report.append("- ").append(markdownCell(value)).append('\n');
        }
    }

    private static String markdownCell(String value) {
        return value.replace("\\", "\\\\")
                .replace("|", "\\|")
                .replace("`", "\\`")
                .replace("\r\n", "<br>")
                .replace("\r", "<br>")
                .replace("\n", "<br>");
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
                        escaped.append(String.format(Locale.ROOT, "\\u%04x", (int) character));
                    } else {
                        escaped.append(character);
                    }
                }
            }
        }
        return escaped.append('"').toString();
    }
}
