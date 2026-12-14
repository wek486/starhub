package com.starhub.core;

import com.starhub.common.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PingController {
    @GetMapping("/api/v1/ping")
    public ApiResponse<String> ping(@RequestAttribute String requestId) {
        return ApiResponse.ok("pong", requestId);
    }
}
