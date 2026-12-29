package io.harnessdg.common.exception;

import java.util.*;

public class ApiError extends RuntimeException {
    public final int status;
    public final String code;
    public final boolean retryable;
    public final Map<String, Object> details;

    public ApiError(int status, String message) {
        this(status, defaultCode(status), message, status == 429 || status == 503, Map.of());
    }

    public ApiError(int status, String code, String message) {
        this(status, code, message, status == 429 || status == 503, Map.of());
    }

    public ApiError(int status, String code, String message, boolean retryable, Map<String, Object> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryable = retryable;
        this.details = details == null ? Map.of() : details;
    }

    public static String defaultCode(int status) {
        return switch (status) {
            case 400 -> "BAD_REQUEST";
            case 401 -> "UNAUTHORIZED";
            case 403 -> "FORBIDDEN";
            case 404 -> "NOT_FOUND";
            case 409 -> "CONFLICT";
            case 413 -> "PAYLOAD_TOO_LARGE";
            case 416 -> "RANGE_NOT_SATISFIABLE";
            case 422 -> "VALIDATION_ERROR";
            case 429 -> "RATE_LIMITED";
            case 503 -> "SERVICE_UNAVAILABLE";
            case 507 -> "INSUFFICIENT_STORAGE";
            default -> "INTERNAL_ERROR";
        };
    }

    public static void check(boolean condition, String message) {
        if (!condition) throw new ApiError(422, "VALIDATION_ERROR", message);
    }

    public static void check(boolean condition, int status, String code, String message) {
        if (!condition) throw new ApiError(status, code, message);
    }
}
