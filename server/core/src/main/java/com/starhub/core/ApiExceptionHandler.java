package com.starhub.core;

import com.starhub.common.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiResponse<Void>> business(ResponseStatusException ex, HttpServletRequest req) {
        return error(ex.getStatusCode().value(), ex.getReason(), req);
    }

    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> tooLarge(Exception ex, HttpServletRequest req) {
        return error(413, "每张图片最大 5 MiB", req);
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.multipart.support.MissingServletRequestPartException.class})
    public ResponseEntity<ApiResponse<Void>> invalidArgument(HttpServletRequest req) {
        return error(400, "参数格式不正确", req);
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
    public ResponseEntity<ApiResponse<Void>> database(Exception ex, HttpServletRequest req) {
        log.error("Database failure requestId={}", req.getAttribute("requestId"), ex);
        return error(503, "数据服务暂时不可用", req);
    }

    private ResponseEntity<ApiResponse<Void>> error(int code, String message, HttpServletRequest req) {
        String requestId = (String) req.getAttribute("requestId");
        return ResponseEntity.status(code).body(ApiResponse.error(code, message, requestId));
    }
}
