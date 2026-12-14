package com.starhub.common;

public record ApiResponse<T>(int code, String message, T data, String requestId) {
    public static <T> ApiResponse<T> ok(T data, String requestId) {
        return new ApiResponse<>(200, "OK", data, requestId);
    }

    public static ApiResponse<Void> error(int code, String message, String requestId) {
        return new ApiResponse<>(code, message, null, requestId);
    }
}
