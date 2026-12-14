package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Merchant redemption API (V0.8), routed by the gateway as /api/v1/merchant/**. Same token check as
 * the student API (MarketingGuard); rights come only from shop_member.
 */
@RestController
@RequestMapping("/api/v1/merchant")
class MerchantController {
    private final Merchants merchants;
    private final ShopLimiter limiter;

    MerchantController(Merchants merchants, ShopLimiter limiter) {
        this.merchants = merchants;
        this.limiter = limiter;
    }

    record Refusal(String reason, Merchants.Preview voucher) {}

    @GetMapping("/me")
    ApiResponse<Merchants.Me> me(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student staff,
                                 @RequestAttribute String requestId) {
        return ApiResponse.ok(merchants.me(staff.userId()), requestId);
    }

    @PostMapping("/vouchers/preview")
    ApiResponse<Merchants.Preview> preview(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student staff,
                                           @RequestBody Merchants.Form form, @RequestAttribute String requestId) {
        return ApiResponse.ok(merchants.preview(staff.userId(), form), requestId);
    }

    /**
     * 200: redeemed (or the original result of the same Idempotency-Key). 409: ALREADY_REDEEMED,
     * EXPIRED, KEY_REUSED. 404: unknown or other shop's code. 429: shop limit, with Retry-After.
     */
    @PostMapping("/vouchers/redeem")
    ResponseEntity<ApiResponse<?>> redeem(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student staff,
                                          @RequestBody Merchants.Form form,
                                          @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                          @RequestAttribute String requestId) {
        Merchants.Shop shop = merchants.member(staff.userId(), form == null ? null : form.shopId());
        long wait = limiter.acquire(shop.shopId());
        if (wait == -2) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new ApiResponse<>(503, "核销限流服务不可用，请稍后重试", new Refusal("UNAVAILABLE", null), requestId));
        }
        if (wait > 0) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", Long.toString(wait))
                    .body(new ApiResponse<>(429, "本店核销请求过于频繁，请稍后重试", new Refusal("RATE_LIMITED", null), requestId));
        }
        Merchants.Result result = merchants.redeem(staff.userId(), form, key, requestId);
        int code = result.status().value();
        ApiResponse<?> body = result.reason() == null
                ? new ApiResponse<>(code, result.message(), result.redemption(), requestId)
                : new ApiResponse<>(code, result.message(), new Refusal(result.reason(), result.voucher()), requestId);
        return ResponseEntity.status(result.status()).body(body);
    }

    @GetMapping("/redemptions")
    ApiResponse<List<Merchants.Redemption>> history(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student staff,
                                                    @RequestParam Long shopId,
                                                    @RequestParam(defaultValue = "30") int limit,
                                                    @RequestAttribute String requestId) {
        return ApiResponse.ok(merchants.history(staff.userId(), shopId, limit), requestId);
    }
}
