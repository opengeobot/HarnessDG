package io.harnessdg;

import java.util.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

class ApiError extends RuntimeException {
    final int status;
    final String code;
    final boolean retryable;
    final Map<String, Object> details;

    ApiError(int status, String message) {
        this(status, defaultCode(status), message, status == 429 || status == 503, Map.of());
    }

    ApiError(int status, String code, String message) {
        this(status, code, message, status == 429 || status == 503, Map.of());
    }

    ApiError(int status, String code, String message, boolean retryable, Map<String, Object> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryable = retryable;
        this.details = details == null ? Map.of() : details;
    }

    static String defaultCode(int status) {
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

    static void check(boolean condition, String message) {
        if (!condition) throw new ApiError(422, "VALIDATION_ERROR", message);
    }

    static void check(boolean condition, int status, String code, String message) {
        if (!condition) throw new ApiError(status, code, message);
    }
}

@RestControllerAdvice
class Errors {
    private ResponseEntity<Map<String, Object>> build(ApiError error, HttpServletRequest req) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", error.code);
        body.put("message", error.getMessage());
        body.put("request_id", req == null ? "" : Objects.toString(req.getAttribute(RequestIdFilter.ATTR), ""));
        body.put("retryable", error.retryable);
        body.putAll(error.details);
        return ResponseEntity.status(error.status).body(body);
    }

    @ExceptionHandler(ApiError.class)
    ResponseEntity<Map<String, Object>> report(ApiError error, HttpServletRequest req) {
        return build(error, req);
    }

    @ExceptionHandler(EmptyResultDataAccessException.class)
    ResponseEntity<Map<String, Object>> missing(HttpServletRequest req) {
        return build(new ApiError(404, "NOT_FOUND", "找不到该资源或没有访问权限"), req);
    }

    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<Map<String, Object>> conflict(HttpServletRequest req) {
        return build(new ApiError(409, "CONFLICT", "标识、代码或逻辑路径重复，请检查后重试"), req);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<Map<String, Object>> tooLarge(HttpServletRequest req) {
        return build(new ApiError(413, "PAYLOAD_TOO_LARGE", "单个上传请求超过服务端限额"), req);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException ex, HttpServletRequest req) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof ApiError apiError) return build(apiError, req);
        }
        return build(new ApiError(400, "BAD_REQUEST", "请求体格式无效，请检查 JSON 参数"), req);
    }

    @ExceptionHandler({
        MethodArgumentTypeMismatchException.class,
        MissingServletRequestParameterException.class,
        MissingServletRequestPartException.class,
        ServletRequestBindingException.class
    })
    ResponseEntity<Map<String, Object>> badParam(HttpServletRequest req) {
        return build(new ApiError(400, "BAD_REQUEST", "请求参数无效或缺失"), req);
    }

    @ExceptionHandler(MultipartException.class)
    ResponseEntity<Map<String, Object>> badMultipart(MultipartException ex, HttpServletRequest req) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            String name = cause.getClass().getSimpleName();
            if (cause instanceof MaxUploadSizeExceededException
                    || name.contains("SizeLimit") || name.contains("FileSize")) {
                return tooLarge(req);
            }
        }
        return build(new ApiError(400, "BAD_REQUEST", "文件上传请求格式无效"), req);
    }
}
