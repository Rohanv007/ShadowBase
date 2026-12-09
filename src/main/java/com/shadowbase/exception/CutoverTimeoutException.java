package com.shadowbase.exception;

/** Raised when PostgreSQL's lock timeout safely aborts the cutover transaction. */
public final class CutoverTimeoutException extends ShadowBaseException {
    public CutoverTimeoutException(String message, Throwable cause) {
        super("CUTOVER_TIMEOUT", 504, message, cause);
    }
}
