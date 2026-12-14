package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/** Same error envelope as Core: {code, message, data:null, requestId}. */
@RestControllerAdvice
class ApiErrors {
    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ApiResponse<Void>> business(ResponseStatusException ex, HttpServletRequest req) {
        return error(ex.getStatusCode().value(), ex.getReason(), req);
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class})
    ResponseEntity<ApiResponse<Void>> invalid(HttpServletRequest req) {
        return error(400, "参数格式不正确", req);
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class,
            RedisConnectionFailureException.class})
    ResponseEntity<ApiResponse<Void>> unavailable(Exception ex, HttpServletRequest req) {
        log.error("Dependency failure requestId={}", req.getAttribute("requestId"), ex);
        return error(503, "营销服务暂时不可用", req);
    }

    private ResponseEntity<ApiResponse<Void>> error(int code, String message, HttpServletRequest req) {
        return ResponseEntity.status(code).body(ApiResponse.error(code, message, (String) req.getAttribute("requestId")));
    }
}
