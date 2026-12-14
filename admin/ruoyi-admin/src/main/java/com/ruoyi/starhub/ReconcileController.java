package com.ruoyi.starhub;

import com.ruoyi.common.annotation.Log;
import com.ruoyi.common.enums.BusinessType;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * V0.8 Redis/MySQL reconciliation and anomaly handling.
 * starhub:reconcile:list   read reports, anomalies, compensations and the ops log; run a read-only check.
 * starhub:reconcile:handle retry / return / close / hold one request, each with a reason. There is no
 * bulk or "clear everything" action: every handler acts on one requestId after re-checking its state.
 */
@RestController
@RequestMapping("/starhub/reconcile")
public class ReconcileController {
    private final MarketingProxy marketing;

    public ReconcileController(MarketingProxy marketing) {
        this.marketing = marketing;
    }

    /** Campaign picker for operators who have the reconcile menu but not the campaign menu. */
    @GetMapping("/campaigns")
    @PreAuthorize("@ss.hasPermi('starhub:reconcile:list')")
    public ResponseEntity<byte[]> campaigns() {
        return marketing.call("GET", "campaigns", null);
    }

    @PostMapping("/campaigns/{id}/run")
    @PreAuthorize("@ss.hasPermi('starhub:reconcile:list')")
    @Log(title = "活动对账", businessType = BusinessType.OTHER)
    public ResponseEntity<byte[]> run(@PathVariable long id) {
        return marketing.call("POST", "campaigns/" + id + "/reconcile", "{}", 30);
    }

    @GetMapping("/campaigns/{id}/runs")
    @PreAuthorize("@ss.hasPermi('starhub:reconcile:list')")
    public ResponseEntity<byte[]> runs(@PathVariable long id, @RequestParam(defaultValue = "20") int limit) {
        return marketing.call("GET", "campaigns/" + id + "/reconcile/runs?limit=" + Math.max(1, Math.min(limit, 100)), null);
    }

    @GetMapping("/campaigns/{id}/anomalies")
    @PreAuthorize("@ss.hasPermi('starhub:reconcile:list')")
    public ResponseEntity<byte[]> anomalies(@PathVariable long id) {
        return marketing.call("GET", "campaigns/" + id + "/anomalies", null, 30);
    }

    @GetMapping("/campaigns/{id}/compensations")
    @PreAuthorize("@ss.hasPermi('starhub:reconcile:list')")
    public ResponseEntity<byte[]> compensations(@PathVariable long id, @RequestParam(required = false) String state) {
        if (state != null && !state.matches("PENDING|DONE|VERIFY|HELD|RESOLVED"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return marketing.call("GET", "campaigns/" + id + "/compensations" + (state == null ? "" : "?state=" + state), null);
    }

    @GetMapping("/ops")
    @PreAuthorize("@ss.hasPermi('starhub:reconcile:list')")
    public ResponseEntity<byte[]> ops(@RequestParam(required = false) Long campaignId,
                                      @RequestParam(required = false) String requestId,
                                      @RequestParam(defaultValue = "50") int limit) {
        StringBuilder path = new StringBuilder("ops?limit=").append(Math.max(1, Math.min(limit, 200)));
        if (campaignId != null) path.append("&campaignId=").append(campaignId);
        if (requestId != null && !requestId.isBlank()) path.append("&requestId=").append(MarketingProxy.query(requestId));
        return marketing.call("GET", path.toString(), null);
    }

    /** Body {campaignId, requestId, action: RETRY|RETURN|CLOSE|HOLD, reason}. */
    @PostMapping(value = "/act", consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("@ss.hasPermi('starhub:reconcile:handle')")
    @Log(title = "领取异常处置", businessType = BusinessType.UPDATE)
    public ResponseEntity<byte[]> act(@RequestBody String body) {
        return marketing.call("POST", "anomalies/act", body, 30);
    }
}
