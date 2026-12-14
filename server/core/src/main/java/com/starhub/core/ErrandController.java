package com.starhub.core;

import com.starhub.common.ApiResponse;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;

/** V0.11 errand API: students under /api/v1, platform review under /internal/admin (RuoYi proxy). */
@RestController
public class ErrandController {
    private final Errands service;

    public ErrandController(Errands service) {
        this.service = service;
    }

    @PostMapping("/api/v1/errands")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<Errands.Errand> post(@AuthenticationPrincipal StudentSession student,
            @RequestHeader(name="Idempotency-Key", required=false) String key,
            @RequestBody Errands.Post form, @RequestAttribute String requestId) {
        return ApiResponse.ok(service.post(student.userId(), key, form, requestId), requestId);
    }

    @GetMapping("/api/v1/errands")
    public ApiResponse<List<Errands.Errand>> hall(@AuthenticationPrincipal StudentSession student,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(service.hall(student.userId()), requestId);
    }

    @GetMapping("/api/v1/errands/{id}")
    public ApiResponse<Errands.Errand> detail(@AuthenticationPrincipal StudentSession student,
            @PathVariable long id, @RequestAttribute String requestId) {
        return ApiResponse.ok(service.detail(student.userId(), id), requestId);
    }

    @PostMapping("/api/v1/errands/{id}/{action:grab|pickup|deliver|release|confirm|cancel}")
    public ApiResponse<Errands.Errand> act(@AuthenticationPrincipal StudentSession student,
            @PathVariable long id, @PathVariable String action,
            @RequestHeader(name="Idempotency-Key", required=false) String key,
            @RequestBody(required=false) Errands.Command body, @RequestAttribute String requestId) {
        return ApiResponse.ok(service.act(student.userId(), id, action, key, body, requestId), requestId);
    }

    @GetMapping("/api/v1/me/errands")
    public ApiResponse<List<Errands.Errand>> mine(@AuthenticationPrincipal StudentSession student,
            @RequestParam(defaultValue="requester") String side, @RequestAttribute String requestId) {
        return ApiResponse.ok(service.mine(student.userId(), side), requestId);
    }

    @GetMapping("/api/v1/me/runner")
    public ApiResponse<Errands.Runner> runner(@AuthenticationPrincipal StudentSession student,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(service.runner(student.userId()), requestId);
    }

    @PostMapping("/api/v1/me/runner")
    public ApiResponse<Errands.Runner> apply(@AuthenticationPrincipal StudentSession student,
            @RequestBody Errands.Apply form, @RequestAttribute String requestId) {
        return ApiResponse.ok(service.apply(student.userId(), form), requestId);
    }

    @GetMapping("/api/v1/me/errand-notices")
    public ApiResponse<Errands.Notices> notices(@AuthenticationPrincipal StudentSession student,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(service.notices(student.userId()), requestId);
    }

    public record ReadUpTo(long upTo) {}

    @PostMapping("/api/v1/me/errand-notices/read")
    public ApiResponse<Errands.Notices> read(@AuthenticationPrincipal StudentSession student,
            @RequestBody ReadUpTo body, @RequestAttribute String requestId) {
        service.read(student.userId(), body.upTo());
        return ApiResponse.ok(service.notices(student.userId()), requestId);
    }

    @GetMapping("/internal/admin/runners")
    public ApiResponse<List<Errands.Runner>> runners(@RequestParam(defaultValue="PENDING") String state,
            @RequestAttribute String requestId) {
        return ApiResponse.ok(service.runners(state), requestId);
    }

    @PostMapping("/internal/admin/runners/{userId}/review")
    public ApiResponse<Errands.Runner> review(@AuthenticationPrincipal Long operator, @PathVariable long userId,
            @RequestBody Errands.Review form, @RequestAttribute String requestId) {
        return ApiResponse.ok(service.review(operator, userId, form), requestId);
    }
}

/** Expires, reassigns and auto-completes overdue errands. Each errand changes in its own transaction. */
@Component
class ErrandTimeoutJob {
    private static final Logger log = LoggerFactory.getLogger(ErrandTimeoutJob.class);
    private final Errands service;
    private final JdbcTemplate db;

    ErrandTimeoutJob(Errands service, JdbcTemplate db) {
        this.service = service;
        this.db = db;
    }

    private Boolean ready;

    @Scheduled(fixedDelayString="${starhub.errand.scan-ms:15000}")
    void scan() {
        // A database not yet migrated with infra/v11.sql has no errands: say so once, then stay quiet.
        if (ready == null) {
            ready = db.queryForObject("""
                SELECT COUNT(*)>0 FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='errand_task'
                """, Boolean.class);
            if (!ready) log.warn("errand_task is missing: apply infra/v11.sql to enable errands");
        }
        if (!ready) return;
        long last = 0;
        while (true) {
            var page = db.queryForList("""
                SELECT id FROM errand_task WHERE state IN ('OPEN','ACCEPTED','PICKED_UP','DELIVERED')
                  AND deadline_at<=UTC_TIMESTAMP(3) AND id>? ORDER BY id LIMIT 100
                """, Long.class, last);
            for (Long id : page) {
                try {
                    service.timeout(id, "errand-timeout-" + UUID.randomUUID());
                } catch (RuntimeException ex) {
                    // A concurrent user command won the row: the next scan looks again.
                    log.warn("Errand {} timeout skipped: {}", id, ex.getMessage());
                }
            }
            if (page.size() < 100) return;
            last = page.getLast();
        }
    }
}
