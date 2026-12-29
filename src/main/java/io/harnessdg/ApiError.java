package io.harnessdg;

import java.util.Map;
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
    ApiError(int status, String message) {
        super(message);
        this.status = status;
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new ApiError(422, message);
    }
}

@RestControllerAdvice
class Errors {
    @ExceptionHandler(ApiError.class)
    ResponseEntity<?> report(ApiError error) {
        return ResponseEntity.status(error.status).body(Map.of("message", error.getMessage()));
    }

    @ExceptionHandler(EmptyResultDataAccessException.class)
    ResponseEntity<?> missing() {
        return report(new ApiError(404, "找不到该资源或没有访问权限"));
    }

    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<?> conflict() {
        return report(new ApiError(409, "标识或分片内文件名重复，请检查后重试"));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<?> tooLarge() {
        return report(new ApiError(413, "单个文件不能超过 64 MiB"));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> unreadable(HttpMessageNotReadableException ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof ApiError apiError) return report(apiError);
        }
        return report(new ApiError(400, "请求体格式无效，请检查 JSON 参数"));
    }

    @ExceptionHandler({
        MethodArgumentTypeMismatchException.class,
        MissingServletRequestParameterException.class,
        MissingServletRequestPartException.class,
        ServletRequestBindingException.class
    })
    ResponseEntity<?> badParam() {
        return report(new ApiError(400, "请求参数无效或缺失"));
    }

    @ExceptionHandler(MultipartException.class)
    ResponseEntity<?> badMultipart(MultipartException ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            String name = cause.getClass().getSimpleName();
            if (cause instanceof MaxUploadSizeExceededException
                    || name.contains("SizeLimit") || name.contains("FileSize")) {
                return tooLarge();
            }
        }
        return report(new ApiError(400, "文件上传请求格式无效"));
    }
}
