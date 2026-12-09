package com.shadowbase.exception;

/** Raised when DDL is unsupported or unsafe for ShadowBase's migration strategy. */
public final class UnsafeDdlException extends ShadowBaseException {
    public UnsafeDdlException(String message) {
        super("UNSAFE_DDL", 400, message);
    }
}
