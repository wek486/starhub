package com.starhub.marketing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Returns the Redis reservation of a request that failed for a deterministic reason without any
 * voucher. Each row is locked, re-checked (request FAILED, no voucher for that request id, user
 * holds no voucher) and returned through a Lua script that runs at most once per request id.
 * Anything that cannot be confirmed goes to VERIFY and is never returned automatically.
 */
@Component
public class Compensator {
    private static final Logger log = LoggerFactory.getLogger(Compensator.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Reservations redis;
    private final boolean enabled;

    Compensator(JdbcTemplate db, PlatformTransactionManager manager, Reservations redis,
                @Value("${starhub.marketing.worker.enabled:true}") boolean enabled) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.redis = redis;
        this.enabled = enabled;
    }

    record Task(String requestId, long campaignId, long userId) {}

    @Scheduled(fixedDelayString = "${starhub.marketing.compensation.ms:2000}")
    void run() {
        if (!enabled) return;
        try {
            for (String id : db.queryForList("""
                    SELECT request_id FROM claim_compensation WHERE state='PENDING' ORDER BY updated_at LIMIT 50
                    """, String.class)) {
                tx.executeWithoutResult(status -> once(id));
            }
        } catch (RuntimeException ex) {
            log.warn("Compensation scan failed: {}", ex.toString());
        }
    }

    /**
     * One locked attempt; also called by an administrator's safe retry (inside its transaction).
     * Returns the new state, or null when the row is not PENDING (already handled elsewhere).
     */
    String once(String requestId) {
        var rows = db.query("""
            SELECT request_id,campaign_id,user_id FROM claim_compensation
            WHERE request_id=? AND state='PENDING' FOR UPDATE SKIP LOCKED
            """, (rs, n) -> new Task(rs.getString(1), rs.getLong(2), rs.getLong(3)), requestId);
        if (rows.isEmpty()) return null;
        Task task = rows.getFirst();
        String claim = db.query("SELECT state FROM claim_request WHERE request_id=?", (rs, n) -> rs.getString(1),
                requestId).stream().findFirst().orElse(null);
        boolean voucher = !db.query("""
            SELECT 1 FROM voucher WHERE request_id=? OR (campaign_id=? AND user_id=?)
            """, (rs, n) -> 1, requestId, task.campaignId(), task.userId()).isEmpty();
        String result;
        if (!"FAILED".equals(claim) || voucher) result = "NOT_ELIGIBLE";
        else result = redis.compensate(task.campaignId(), task.userId(), requestId);
        String next = switch (result) {
            case "RETURNED", "ALREADY" -> "DONE";
            case "STOCK_MISSING" -> "PENDING";
            default -> "VERIFY";
        };
        db.update("""
            UPDATE claim_compensation SET state=?,attempts=attempts+1,updated_at=UTC_TIMESTAMP(3) WHERE request_id=?
            """, next, requestId);
        if ("VERIFY".equals(next)) log.error("Compensation {} needs verification: {}", requestId, result);
        else if ("DONE".equals(next)) log.info("Compensation {} {}", requestId, result);
        return next + ":" + result;
    }
}
