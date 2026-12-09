package com.shadowbase.exception;

import java.util.Objects;

/** Base type for expected ShadowBase domain failures that can be returned by the API. */
public abstract class ShadowBaseException extends RuntimeException {
    private final String errorCode;
    private final int httpStatusHint;

    protected ShadowBaseException(String errorCode, int httpStatusHint, String message) {
        super(Objects.requireNonNull(message, "message must not be null"));
        if (errorCode == null || errorCode.isBlank()) {
            throw new IllegalArgumentException("errorCode must not be null or blank");
        }
        if (httpStatusHint < 400 || httpStatusHint > 599) {
            throw new IllegalArgumentException("httpStatusHint must be between 400 and 599");
        }
        this.errorCode = errorCode;
        this.httpStatusHint = httpStatusHint;
    }

    protected ShadowBaseException(String errorCode, int httpStatusHint, String message,
                                  Throwable cause) {
        super(Objects.requireNonNull(message, "message must not be null"), cause);
        if (errorCode == null || errorCode.isBlank()) {
            throw new IllegalArgumentException("errorCode must not be null or blank");
        }
        if (httpStatusHint < 400 || httpStatusHint > 599) {
            throw new IllegalArgumentException("httpStatusHint must be between 400 and 599");
        }
        this.errorCode = errorCode;
        this.httpStatusHint = httpStatusHint;
    }

    public final String getErrorCode() {
        return errorCode;
    }

    public final int getHttpStatusHint() {
        return httpStatusHint;
    }

    public final String toJson() {
        return "{\"errorCode\":" + jsonString(errorCode)
                + ",\"message\":" + jsonString(getMessage()) + "}";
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
}
