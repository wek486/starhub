package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import java.time.Instant;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/marketing")
class MarketingController {
    private final ClaimService claims;
    private final CampusLookup campuses;

    MarketingController(ClaimService claims, CampusLookup campuses) {
        this.claims = claims;
        this.campuses = campuses;
    }

    record Health(String service, String status) {}

    /** viewerId is kept from V0.6 for compatibility. serverTime lets the page count down without trusting the device clock. */
    record Campaigns(String viewerId, List<ClaimService.View> items, String notice, Instant serverTime) {}

    record Detail(ClaimService.View campaign, Instant serverTime) {}

    record Refusal(String reason, ClaimService.Claim claim) {}

    /** Public. Reports liveness only: no version, host, dependency or instance detail. */
    @GetMapping("/health")
    ApiResponse<Health> health(@RequestAttribute String requestId) {
        return ApiResponse.ok(new Health("starhub-marketing", "UP"), requestId);
    }

    private long campus(StudentToken.Student student, String token) {
        return campuses.campus(student, token);
    }

    /** Campaigns of the caller's campus. remaining comes from the Redis counter when present (display only). */
    @GetMapping("/campaigns")
    ApiResponse<Campaigns> campaigns(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student student,
                                     @RequestAttribute(MarketingGuard.TOKEN) String token,
                                     @RequestAttribute String requestId) {
        var items = claims.list(student.userId(), campus(student, token));
        return ApiResponse.ok(new Campaigns(Long.toString(student.userId()), items,
                items.isEmpty() ? "本校暂时没有限量活动" : "余量来自 Redis 实时计数，仅供参考，以领取结果为准", Instant.now()),
                requestId);
    }

    @GetMapping("/campaigns/{id}")
    ApiResponse<Detail> campaign(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student student,
                                 @RequestAttribute(MarketingGuard.TOKEN) String token,
                                 @PathVariable long id, @RequestAttribute String requestId) {
        return ApiResponse.ok(new Detail(claims.detail(student.userId(), campus(student, token), id), Instant.now()),
                requestId);
    }

    /** 202 + PROCESSING means accepted, not issued. The final result comes from GET /claims/{requestId}. */
    @PostMapping("/campaigns/{id}/claims")
    ResponseEntity<ApiResponse<?>> claim(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student student,
                                         @RequestAttribute(MarketingGuard.TOKEN) String token,
                                         @PathVariable long id,
                                         @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                         @RequestAttribute String requestId) {
        var answer = claims.claim(student.userId(), campus(student, token), id, key, requestId);
        int code = answer.status().value();
        ApiResponse<?> body = answer.reason() == null
                ? new ApiResponse<>(code, answer.message(), answer.claim(), requestId)
                : new ApiResponse<>(code, answer.message(), new Refusal(answer.reason(), answer.claim()), requestId);
        return ResponseEntity.status(answer.status()).body(body);
    }

    @GetMapping("/claims/{requestId}")
    ApiResponse<ClaimService.Claim> result(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student student,
                                           @PathVariable("requestId") String claimId,
                                           @RequestAttribute String requestId) {
        return ApiResponse.ok(claims.status(student.userId(), claimId), requestId);
    }

    @GetMapping("/me/vouchers")
    ApiResponse<List<ClaimService.Voucher>> vouchers(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student student,
                                                     @RequestAttribute String requestId) {
        return ApiResponse.ok(claims.vouchers(student.userId()), requestId);
    }

    /** V0.8: the only response that carries a usable code; owner only, never cached (no-store). */
    @GetMapping("/me/vouchers/{id}/code")
    ApiResponse<ClaimService.VoucherCode> code(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student student,
                                               @PathVariable long id, @RequestAttribute String requestId) {
        return ApiResponse.ok(claims.code(student.userId(), id), requestId);
    }
}
