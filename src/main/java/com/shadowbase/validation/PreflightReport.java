package com.shadowbase.validation;

import java.util.List;
import java.util.Objects;

/** Result of catalog checks that must pass before a shadow migration can begin. */
public record PreflightReport(boolean passed, List<String> warnings,
                              List<String> blockingIssues) {
    public PreflightReport {
        warnings = List.copyOf(Objects.requireNonNull(warnings, "warnings must not be null"));
        blockingIssues = List.copyOf(
                Objects.requireNonNull(blockingIssues, "blockingIssues must not be null"));
        if (passed != blockingIssues.isEmpty()) {
            throw new IllegalArgumentException("passed must match whether blocking issues are empty");
        }
    }
}
