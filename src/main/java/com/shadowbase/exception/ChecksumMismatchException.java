package com.shadowbase.exception;

/** Raised when live and shadow table row counts or checksums do not match. */
public final class ChecksumMismatchException extends ShadowBaseException {
    public ChecksumMismatchException(String message) {
        super("CHECKSUM_MISMATCH", 409, message);
    }
}
