package io.harnessdg.common.exception;

import io.harnessdg.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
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

@RestControllerAdvice
public class GlobalExceptionHandler {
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
    public ResponseEntity<Map<String, Object>> report(ApiError error, HttpServletRequest req) {
        return build(error, req);
    }

    @ExceptionHandler(EmptyResultDataAccessException.class)
    public ResponseEntity<Map<String, Object>> missing(HttpServletRequest req) {
        return build(new ApiError(404, "NOT_FOUND", "找不到该资源或没有访问权限"), req);
    }

    @ExceptionHandler(DuplicateKeyException.class)
    public ResponseEntity<Map<String, Object>> conflict(HttpServletRequest req) {
        return build(new ApiError(409, "CONFLICT", "标识、代码或逻辑路径重复，请检查后重试"), req);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> tooLarge(HttpServletRequest req) {
        return build(new ApiError(413, "PAYLOAD_TOO_LARGE", "单个上传请求超过服务端限额"), req);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException ex, HttpServletRequest req) {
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
    public ResponseEntity<Map<String, Object>> badParam(HttpServletRequest req) {
        return build(new ApiError(400, "BAD_REQUEST", "请求参数无效或缺失"), req);
    }

    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<Map<String, Object>> badMultipart(MultipartException ex, HttpServletRequest req) {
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
