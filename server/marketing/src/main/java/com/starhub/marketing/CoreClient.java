package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;

/**
 * Reuses Core's existing trusted query GET /api/v1/me with the student's own token. A blank URL
 * (Nacos profile) lets Spring Cloud LoadBalancer pick a starhub-core instance.
 */
@FeignClient(name = "starhub-core", url = "${starhub.core.url}")
interface CoreClient {
    record Profile(String id, String username, long campusId, String campusName) {}

    @GetMapping("/api/v1/me")
    ApiResponse<Profile> me(@RequestHeader("Authorization") String authorization);
}
