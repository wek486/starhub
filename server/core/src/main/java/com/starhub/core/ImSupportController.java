package com.starhub.core;

import com.starhub.common.ApiResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * V0.9 read-only facts for the IM service, which owns no listing or account data. Internal only:
 * the gateway routes /api/v1/** and never /internal/**, Core listens on loopback, and StudentSecurity
 * requires the internal key (ROLE_INTERNAL). IM applies the visibility rules (same campus, state)
 * before anything reaches a student. Nothing here writes.
 */
@RestController
@RequestMapping("/internal/im")
public class ImSupportController {
    public record ImListing(String id, long campusId, String sellerId, String sellerName, String status, String title,
                            long priceCent, String image) {}

    public record ImUser(String id, String name, long campusId) {}

    private final ImSupportMapper mapper;

    public ImSupportController(ImSupportMapper mapper) {
        this.mapper = mapper;
    }

    @GetMapping("/listings/{id}")
    public ApiResponse<ImListing> listing(@PathVariable long id, @RequestAttribute String requestId) {
        ImListing listing = mapper.listing(id);
        if (listing == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "商品不存在");
        return ApiResponse.ok(listing, requestId);
    }

    @GetMapping("/users/{id}")
    public ApiResponse<ImUser> user(@PathVariable long id, @RequestAttribute String requestId) {
        ImUser user = mapper.user(id);
        if (user == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "用户不存在");
        return ApiResponse.ok(user, requestId);
    }

    public record Blocked(boolean blocked) {}

    /** V0.24: IM refuses new conversations and messages between users when either blocked the other. */
    @GetMapping("/blocks")
    public ApiResponse<Blocked> blocks(@RequestParam long a, @RequestParam long b, @RequestAttribute String requestId) {
        return ApiResponse.ok(new Blocked(mapper.blocked(a, b)), requestId);
    }
}
