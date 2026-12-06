package com.shadowbase.report;

import com.shadowbase.metrics.MigrationMetrics;
import com.shadowbase.metrics.MigrationPhase;
import com.shadowbase.model.MigrationRequest;
import com.shadowbase.validation.PreflightReport;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public final class ReportExporterTest {
    private ReportExporterTest() {
    }

    public static void main(String[] args) throws IOException {
        exportsEscapedJsonAndPreflightMarkdown();
        System.out.println("ReportExporterTest passed");
    }

    private static void exportsEscapedJsonAndPreflightMarkdown() throws IOException {
        Path outputDirectory = Files.createTempDirectory("shadowbase-report-test");
        try {
            String sql = "ALTER TABLE \"user|data\" ADD COLUMN note TEXT DEFAULT 'a\"b\\c'";
            MigrationRequest request = new MigrationRequest(
                    "user|data", "_shadow_user_data", "ADD COLUMN note TEXT",
                    sql, List.of(), Map.of());
            MigrationMetrics metrics = new MigrationMetrics();
            metrics.transitionTo(MigrationPhase.BACKFILLING);
            metrics.addBackfilledRows(25);
            metrics.addVerificationMismatches(2);
            metrics.transitionTo(MigrationPhase.VERIFYING);
            metrics.complete();
            PreflightReport preflight =
                    new PreflightReport(true, List.of("review | this"), List.of());

            Path jsonPath = ReportExporter.exportJsonReport(outputDirectory, request, metrics);
            Path markdownPath = ReportExporter.exportMarkdownReport(
                    outputDirectory, request, metrics, preflight);
            String json = Files.readString(jsonPath);
            String markdown = Files.readString(markdownPath);

            assertContains(json, "\"targetTableName\": \"user|data\"", "JSON table name");
            assertContains(json, "\"sqlDdlAlteration\": \""
                    + "ALTER TABLE \\\"user|data\\\" ADD COLUMN note TEXT DEFAULT 'a\\\"b\\\\c'\"",
                    "escaped JSON DDL");
            assertContains(json, "\"finalPhaseStatus\": \"COMPLETED\"", "JSON phase");
            assertContains(json, "\"totalRowsBackfilled\": 25", "JSON row count");
            assertContains(json, "\"verificationMismatches\": 2", "JSON mismatches");
            assertContains(json, "\"cutoverLockDurationMillis\": 0", "JSON lock duration");
            assertContains(markdown, "| Target table | user\\|data |", "Markdown escaped table");
            assertContains(markdown, "| Preflight | Passed |", "Markdown preflight result");
            assertContains(markdown, "- review \\| this", "Markdown escaped warning");
            if (!jsonPath.getFileName().toString().matches(
                    "migration-benchmark-\\d{8}T\\d{6}\\.\\d{3}Z\\.json")) {
                throw new AssertionError("JSON report filename must contain a timestamp: "
                        + jsonPath.getFileName());
            }
            if (!markdownPath.getFileName().toString().endsWith(".md")) {
                throw new AssertionError("Markdown report must have an .md extension");
            }
        } finally {
            try (Stream<Path> files = Files.list(outputDirectory)) {
                for (Path file : files.toList()) {
                    Files.delete(file);
                }
            }
            Files.delete(outputDirectory);
        }
    }

    private static void assertContains(String actual, String expected, String description) {
        if (!actual.contains(expected)) {
            throw new AssertionError(description + ": expected <" + expected + "> in <" + actual + ">");
        }
    }
}
