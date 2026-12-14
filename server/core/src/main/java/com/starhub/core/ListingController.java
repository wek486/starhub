package com.starhub.core;

import com.starhub.common.ApiResponse;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/listings")
public class ListingController {
    private final ListingService service;

    public ListingController(ListingService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<ListingService.Page> page(
            @AuthenticationPrincipal StudentSession session,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(service.page(session.userId(), page, size), requestId);
    }

    @GetMapping("/{id}")
    public ApiResponse<Listing> detail(
            @AuthenticationPrincipal StudentSession session,
            @PathVariable long id,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(service.detail(session.userId(), id), requestId);
    }
}
