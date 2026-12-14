package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import java.util.List;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * V0.13 merchant workbench API (gateway: /api/v1/merchant/**, student token required) and the RuoYi
 * review API for shop applications (/internal/marketing/**, internal key and operator id).
 */
@RestController
class MerchantDeskController {
    private final MerchantDesk desk;
    private final CampusLookup profiles;

    MerchantDeskController(MerchantDesk desk, CampusLookup profiles) {
        this.desk = desk;
        this.profiles = profiles;
    }

    // ---- applications ----

    @GetMapping("/api/v1/merchant/applications")
    ApiResponse<List<MerchantDesk.Application>> mine(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student me,
                                                     @RequestAttribute String requestId) {
        return ApiResponse.ok(desk.mine(me.userId()), requestId);
    }

    @PostMapping("/api/v1/merchant/applications")
    ApiResponse<MerchantDesk.Application> apply(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student me,
                                                @RequestAttribute(MarketingGuard.TOKEN) String token,
                                                @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                @RequestBody MerchantDesk.Apply form, @RequestAttribute String requestId) {
        return ApiResponse.ok(desk.apply(me.userId(), profiles.profile(me, token), form, key), requestId);
    }

    @PostMapping("/api/v1/merchant/applications/{id}/withdraw")
    ApiResponse<MerchantDesk.Application> withdraw(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student me,
                                                   @PathVariable long id, @RequestAttribute String requestId) {
        return ApiResponse.ok(desk.withdraw(me.userId(), id), requestId);
    }

    @GetMapping("/internal/marketing/merchant-applications")
    ApiResponse<List<MerchantDesk.Application>> queue(@RequestParam(defaultValue = "PENDING") String state,
                                                      @RequestAttribute String requestId) {
        return ApiResponse.ok(desk.queue(state), requestId);
    }

    @PostMapping("/internal/marketing/merchant-applications/{id}/review")
    ApiResponse<MerchantDesk.Application> review(@RequestAttribute(MarketingGuard.OPERATOR) Long operator,
                                                 @PathVariable long id, @RequestBody MerchantDesk.Review form,
                                                 @RequestAttribute String requestId) {
        return ApiResponse.ok(desk.review(operator, id, form), requestId);
    }

    // ---- staff ----

    @PostMapping("/api/v1/merchant/invites/join")
    ApiResponse<Merchants.Shop> join(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student me,
                                     @RequestAttribute(MarketingGuard.TOKEN) String token,
                                     @RequestBody MerchantDesk.Join form, @RequestAttribute String requestId) {
        return ApiResponse.ok(desk.join(me.userId(), profiles.profile(me, token), form), requestId);
    }

    @GetMapping("/api/v1/merchant/shops/{shopId}/staff")
    ApiResponse<List<MerchantDesk.Staff>> staff(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student me,
                                                @PathVariable long shopId, @RequestAttribute String requestId) {
        return ApiResponse.ok(desk.staff(me.userId(), shopId), requestId);
    }

    @PostMapping("/api/v1/merchant/shops/{shopId}/invites")
    ApiResponse<MerchantDesk.Invite> invite(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student me,
                                            @PathVariable long shopId, @RequestAttribute String requestId) {
        return ApiResponse.ok(desk.invite(me.userId(), shopId), requestId);
    }

    @PostMapping("/api/v1/merchant/shops/{shopId}/staff/{userId}/{action}")
    ApiResponse<MerchantDesk.Staff> setActive(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student me,
                                              @PathVariable long shopId, @PathVariable long userId,
                                              @PathVariable String action, @RequestAttribute String requestId) {
        if (!action.equals("disable") && !action.equals("enable")) throw new ResponseStatusException(NOT_FOUND, "接口不存在");
        return ApiResponse.ok(desk.setActive(me.userId(), shopId, userId, action.equals("enable")), requestId);
    }

    // ---- ledger, report, campaign drafts ----

    @GetMapping("/api/v1/merchant/shops/{shopId}/ledger")
    ApiResponse<MerchantDesk.Ledger> ledger(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student me,
                                            @PathVariable long shopId, @RequestParam(required = false) String from,
                                            @RequestParam(required = false) String to,
                                            @RequestParam(required = false) String cursor,
                                            @RequestParam(defaultValue = "20") int limit,
                                            @RequestAttribute String requestId) {
        return ApiResponse.ok(desk.ledger(me.userId(), shopId, from, to, cursor, limit), requestId);
    }

    @GetMapping("/api/v1/merchant/shops/{shopId}/report")
    ApiResponse<MerchantDesk.Report> report(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student me,
                                            @PathVariable long shopId, @RequestParam(required = false) String from,
                                            @RequestParam(required = false) String to,
                                            @RequestAttribute String requestId) {
        return ApiResponse.ok(desk.report(me.userId(), shopId, from, to), requestId);
    }

    @GetMapping("/api/v1/merchant/shops/{shopId}/campaigns")
    ApiResponse<List<Campaigns.Campaign>> campaigns(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student me,
                                                    @PathVariable long shopId, @RequestAttribute String requestId) {
        return ApiResponse.ok(desk.campaignsOf(me.userId(), shopId), requestId);
    }

    @PostMapping("/api/v1/merchant/shops/{shopId}/campaigns")
    ApiResponse<Campaigns.Campaign> draft(@RequestAttribute(MarketingGuard.STUDENT) StudentToken.Student me,
                                          @PathVariable long shopId, @RequestBody Campaigns.Form form,
                                          @RequestAttribute String requestId) {
        return ApiResponse.ok(desk.draft(me.userId(), shopId, form, requestId), requestId);
    }
}
