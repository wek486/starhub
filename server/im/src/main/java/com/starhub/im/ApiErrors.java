package com.starhub.im;

import com.starhub.common.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

/**
 * Same error envelope as Core and Marketing: {code, message, data, requestId}. Business refusals
 * carry a machine-readable data.reason (e.g. CLIENT_MSG_ID_REUSED, READ_ONLY, SELF_CONVERSATION).
 */
@RestControllerAdvice
class ApiErrors {
    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    /** A refusal with a stable reason code. */
    static final class Refusal extends ResponseStatusException {
        final String reason;

        Refusal(org.springframework.http.HttpStatus status, String reason, String message) {
            super(status, message);
            this.reason = reason;
        }
    }

    @ExceptionHandler(Refusal.class)
    ResponseEntity<ApiResponse<Map<String, String>>> refusal(Refusal ex, HttpServletRequest req) {
        int code = ex.getStatusCode().value();
        return ResponseEntity.status(code).body(new ApiResponse<>(code, ex.getReason(), Map.of("reason", ex.reason),
                (String) req.getAttribute("requestId")));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<ApiResponse<Void>> business(ResponseStatusException ex, HttpServletRequest req) {
        return error(ex.getStatusCode().value(), ex.getReason(), req);
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, MissingServletRequestParameterException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class})
    ResponseEntity<ApiResponse<Void>> invalid(HttpServletRequest req) {
        return error(400, "参数格式不正确", req);
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class,
            RedisConnectionFailureException.class})
    ResponseEntity<ApiResponse<Void>> unavailable(Exception ex, HttpServletRequest req) {
        // Exception class and request id only: SQL parameters could hold private text.
        log.error("Dependency failure requestId={} {}", req.getAttribute("requestId"), ex.getClass().getName());
        return error(503, "消息服务暂时不可用", req);
    }

    private ResponseEntity<ApiResponse<Void>> error(int code, String message, HttpServletRequest req) {
        return ResponseEntity.status(code).body(ApiResponse.error(code, message, (String) req.getAttribute("requestId")));
    }
}
