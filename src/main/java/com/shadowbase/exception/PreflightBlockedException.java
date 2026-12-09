package com.shadowbase.exception;

/** Raised when database state makes a migration unsafe to start or cut over. */
public final class PreflightBlockedException extends ShadowBaseException {
    public PreflightBlockedException(String message) {
        super("PREFLIGHT_BLOCKED", 409, message);
    }
}
