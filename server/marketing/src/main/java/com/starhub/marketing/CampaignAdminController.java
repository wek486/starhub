package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * Administrator commands, called only by the RuoYi starhub module over loopback with the internal
 * key and the verified RuoYi operator id. The gateway never routes /internal/**.
 */
@RestController
@RequestMapping("/internal/marketing")
class CampaignAdminController {
    private final Campaigns campaigns;
    private final Reservations redis;
    private final Recovery recovery;
    private final Reconciler reconciler;
    private final Anomalies anomalies;
    private final OpsLog ops;

    CampaignAdminController(Campaigns campaigns, Reservations redis, Recovery recovery, Reconciler reconciler,
                            Anomalies anomalies, OpsLog ops) {
        this.campaigns = campaigns;
        this.redis = redis;
        this.recovery = recovery;
        this.reconciler = reconciler;
        this.anomalies = anomalies;
        this.ops = ops;
    }

    record Reason(String reason) {}

    record Row(Campaigns.Campaign campaign, String redisStock, String redisPaused) {}

    record Pause(String reason) {}

    @GetMapping("/shops")
    ApiResponse<List<Campaigns.Shop>> shops(@RequestAttribute String requestId) {
        return ApiResponse.ok(campaigns.shops(), requestId);
    }

    @GetMapping("/campaigns")
    ApiResponse<List<Row>> list(@RequestAttribute String requestId) {
        return ApiResponse.ok(campaigns.all().stream().map(c -> {
            String stock = null, paused = null;
            if (c.warmedAt() != null) {
                try {
                    Long value = redis.stock(c.id());
                    stock = value == null ? "MISSING" : value.toString();
                    paused = redis.paused(c.id());
                } catch (RuntimeException redisDown) {
                    stock = "UNAVAILABLE";
                }
            }
            return new Row(c, stock, paused);
        }).toList(), requestId);
    }

    @PostMapping("/campaigns")
    ApiResponse<Campaigns.Campaign> create(@RequestAttribute(MarketingGuard.OPERATOR) Long operator,
                                           @RequestBody Campaigns.Form form, @RequestAttribute String requestId) {
        return ApiResponse.ok(campaigns.create(operator, form, requestId), requestId);
    }

    @PutMapping("/campaigns/{id}")
    ApiResponse<Campaigns.Campaign> edit(@RequestAttribute(MarketingGuard.OPERATOR) Long operator, @PathVariable long id,
                                         @RequestBody Campaigns.Form form, @RequestAttribute String requestId) {
        return ApiResponse.ok(campaigns.edit(operator, id, form, requestId), requestId);
    }

    @PostMapping("/campaigns/{id}/warmup")
    ApiResponse<Campaigns.Campaign> warmup(@RequestAttribute(MarketingGuard.OPERATOR) Long operator,
                                           @PathVariable long id, @RequestAttribute String requestId) {
        return ApiResponse.ok(campaigns.warmup(operator, id, requestId), requestId);
    }

    @PostMapping("/campaigns/{id}/pause")
    ApiResponse<Campaigns.Campaign> pause(@RequestAttribute(MarketingGuard.OPERATOR) Long operator, @PathVariable long id,
                                          @RequestBody(required = false) Pause body, @RequestAttribute String requestId) {
        String reason = body == null ? null : body.reason();
        Campaigns.Campaign c = campaigns.pause(operator, id, reason, requestId);
        ops.record(id, null, "PAUSE", operator, reason == null ? "MANUAL" : reason, "", "PAUSED " + c.pausedReason(),
                "", requestId);
        return ApiResponse.ok(c, requestId);
    }

    /** Read-only pre-resume / pre-rebuild safety check. op = rebuild | resume. */
    @GetMapping("/campaigns/{id}/preflight")
    ApiResponse<Recovery.Preflight> preflight(@PathVariable long id, @RequestParam(defaultValue = "rebuild") String op,
                                              @RequestAttribute String requestId) {
        return ApiResponse.ok(recovery.preflight(id, op), requestId);
    }

    @PostMapping("/campaigns/{id}/resume")
    ApiResponse<Campaigns.Campaign> resume(@RequestAttribute(MarketingGuard.OPERATOR) Long operator,
                                           @PathVariable long id, @RequestBody(required = false) Reason body,
                                           @RequestAttribute String requestId) {
        return ApiResponse.ok(recovery.resume(operator, id, body == null ? null : body.reason(), requestId), requestId);
    }

    @PostMapping("/campaigns/{id}/rebuild")
    ApiResponse<Campaigns.Campaign> rebuild(@RequestAttribute(MarketingGuard.OPERATOR) Long operator,
                                            @PathVariable long id, @RequestBody(required = false) Reason body,
                                            @RequestAttribute String requestId) {
        return ApiResponse.ok(recovery.rebuild(operator, id, body == null ? null : body.reason(), requestId), requestId);
    }

    /** Manual reconciliation: read-only, stores a snapshot. */
    @PostMapping("/campaigns/{id}/reconcile")
    ApiResponse<Reconciler.Report> reconcile(@RequestAttribute(MarketingGuard.OPERATOR) Long operator,
                                             @PathVariable long id, @RequestAttribute String requestId) {
        return ApiResponse.ok(reconciler.runAndStore(id, "MANUAL", operator), requestId);
    }

    @GetMapping("/campaigns/{id}/reconcile/runs")
    ApiResponse<List<Reconciler.Run>> runs(@PathVariable long id, @RequestParam(defaultValue = "20") int limit,
                                           @RequestAttribute String requestId) {
        return ApiResponse.ok(reconciler.runs(id, limit), requestId);
    }

    @GetMapping("/campaigns/{id}/anomalies")
    ApiResponse<List<Anomalies.Anomaly>> anomalies(@PathVariable long id, @RequestAttribute String requestId) {
        return ApiResponse.ok(anomalies.list(id), requestId);
    }

    @GetMapping("/campaigns/{id}/compensations")
    ApiResponse<List<Map<String, Object>>> compensations(@PathVariable long id,
                                                         @RequestParam(required = false) String state,
                                                         @RequestAttribute String requestId) {
        return ApiResponse.ok(anomalies.compensations(id, state), requestId);
    }

    @PostMapping("/anomalies/act")
    ApiResponse<Anomalies.Outcome> act(@RequestAttribute(MarketingGuard.OPERATOR) Long operator,
                                       @RequestBody Anomalies.Action body, @RequestAttribute String requestId) {
        return ApiResponse.ok(anomalies.act(operator, body, requestId), requestId);
    }

    @GetMapping("/ops")
    ApiResponse<List<OpsLog.Entry>> ops(@RequestParam(required = false) Long campaignId,
                                        @RequestParam(required = false) String requestId,
                                        @RequestParam(defaultValue = "50") int limit,
                                        @RequestAttribute(name = "requestId") String trace) {
        return ApiResponse.ok(ops.list(campaignId, requestId, limit), trace);
    }

    @GetMapping("/campaigns/{id}/diagnostics")
    ApiResponse<Map<String, Object>> diagnostics(@PathVariable long id, @RequestAttribute String requestId) {
        return ApiResponse.ok(campaigns.diagnostics(id), requestId);
    }
}
