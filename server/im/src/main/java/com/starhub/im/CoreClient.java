package com.starhub.im;

import com.starhub.common.ApiResponse;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;

/**
 * Core's read-only internal endpoints for IM (/internal/im/**: internal key only, loopback, never
 * routed by the gateway). Core stays the only owner of listings and accounts. A blank URL (Nacos
 * profile) lets Spring Cloud LoadBalancer pick a starhub-core instance.
 */
@FeignClient(name = "starhub-core", url = "${starhub.core.url}")
interface CoreClient {
    /** status is the raw listing state; the listing exists in Core whatever its state. */
    record CoreListing(String id, long campusId, String sellerId, String sellerName, String status, String title,
                       long priceCent, String image) {}

    record CoreUser(String id, String name, long campusId) {}

    @GetMapping("/internal/im/listings/{id}")
    ApiResponse<CoreListing> listing(@RequestHeader("X-Internal-Key") String key, @PathVariable("id") long id);

    @GetMapping("/internal/im/users/{id}")
    ApiResponse<CoreUser> user(@RequestHeader("X-Internal-Key") String key, @PathVariable("id") long id);

    record CoreBlocked(boolean blocked) {}

    /** V0.24: either user blocked the other. */
    @GetMapping("/internal/im/blocks")
    ApiResponse<CoreBlocked> blocks(@RequestHeader("X-Internal-Key") String key,
                                    @org.springframework.web.bind.annotation.RequestParam("a") long a,
                                    @org.springframework.web.bind.annotation.RequestParam("b") long b);
}
