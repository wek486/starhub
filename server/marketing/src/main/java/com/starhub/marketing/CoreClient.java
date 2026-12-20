package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import java.util.List;

/**
 * Reuses Core's existing trusted query GET /api/v1/me with the student's own token. A blank URL
 * (Nacos profile) lets Spring Cloud LoadBalancer pick a starhub-core instance.
 */
@FeignClient(name = "starhub-core", url = "${starhub.core.url}")
interface CoreClient {
    record Profile(String id, String username, long campusId, String campusName) {}

    @GetMapping("/api/v1/me")
    ApiResponse<Profile> me(@RequestHeader("Authorization") String authorization);

    record Dispatch(String orderId,int attempt,long buyer,long campus,String pickup,String destination,int rewardCent) {}
    record Status(String id,String state,int epoch,Long runnerId) {}

    @PostMapping("/internal/dining/dispatch")
    ApiResponse<String> dispatch(@RequestHeader("X-Internal-Key") String key,@RequestBody Dispatch dispatch);

    @PostMapping("/internal/dining/status")
    ApiResponse<List<Status>> status(@RequestHeader("X-Internal-Key") String key,@RequestBody List<Long> ids);
}
