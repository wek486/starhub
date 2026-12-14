package com.starhub.core;

import com.starhub.common.ApiResponse;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
public class PublishingController {
    private final PublishingService service;
    private final PublishingMapper db;
    public record Submission(int version) {}

    public PublishingController(PublishingService service, PublishingMapper db) {
        this.service=service;
        this.db=db;
    }

    @GetMapping("/api/v1/categories")
    public ApiResponse<List<PublishingMapper.Category>> categories(@RequestAttribute String requestId) {
        return ApiResponse.ok(db.categories(),requestId);
    }

    @GetMapping("/api/v1/me/listings")
    public ApiResponse<List<Listing>> mine(@AuthenticationPrincipal StudentSession student,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(db.mine(student.userId()),requestId);
    }

    @PostMapping("/api/v1/listings")
    public ApiResponse<Listing> create(@AuthenticationPrincipal StudentSession student,
            @RequestBody PublishingService.Form form, @RequestAttribute String requestId) {
        return ApiResponse.ok(service.save(student.userId(),null,form,requestId),requestId);
    }

    @PatchMapping("/api/v1/listings/{id}")
    public ApiResponse<Listing> edit(@AuthenticationPrincipal StudentSession student,@PathVariable long id,
            @RequestBody PublishingService.Form form, @RequestAttribute String requestId) {
        return ApiResponse.ok(service.save(student.userId(),id,form,requestId),requestId);
    }

    @PatchMapping("/api/v1/listings/{id}/price")
    public ApiResponse<Listing> price(@AuthenticationPrincipal StudentSession student, @PathVariable long id,
            @RequestBody PublishingService.Price form, @RequestAttribute String requestId) {
        return ApiResponse.ok(service.price(student.userId(), id, form, requestId), requestId);
    }

    @PostMapping("/api/v1/listings/{id}/withdraw")
    public ApiResponse<Listing> withdraw(@AuthenticationPrincipal StudentSession student, @PathVariable long id,
            @RequestBody Submission form, @RequestAttribute String requestId) {
        return ApiResponse.ok(service.withdraw(student.userId(), id, form.version(), requestId), requestId);
    }

    @PostMapping("/api/v1/listings/{id}/submit")
    public ApiResponse<Listing> submit(@AuthenticationPrincipal StudentSession student,@PathVariable long id,
            @RequestBody Submission form,@RequestAttribute String requestId) {
        return ApiResponse.ok(service.submit(student.userId(),id,form.version(),requestId),requestId);
    }

    @GetMapping("/internal/admin/listings")
    public ApiResponse<List<Listing>> queue(@RequestParam(defaultValue="PENDING") String status,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(service.queue(status),requestId);
    }

    @PostMapping("/internal/admin/listings/{id}/review")
    public ApiResponse<Listing> review(@AuthenticationPrincipal Long operator,@PathVariable long id,
            @RequestBody PublishingService.Review review,@RequestAttribute String requestId) {
        return ApiResponse.ok(service.review(operator,id,review,requestId),requestId);
    }
}
