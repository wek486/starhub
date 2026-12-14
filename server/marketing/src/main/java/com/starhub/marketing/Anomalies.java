package com.starhub.marketing;

import java.time.Instant;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * Anomaly list and administrator actions (V0.8). Every anomaly carries one disposition:
 * <ul>
 * <li>SAFE_RETRY: the system can repeat the step itself without risk (idempotent worker transaction,
 *     once-only compensation script). RETRY_EXHAUSTED, COMPENSATION_PENDING, ORPHAN.</li>
 * <li>DEFERRED: an administrator chose to look later (HELD). Nothing runs automatically.</li>
 * <li>MANUAL: a human must decide (NEEDS_VERIFY, STALE_EPOCH). RETURN gives the place back only when
 *     Redis is not ahead of MySQL; CLOSE frees the student's mapping without returning the place.</li>
 * </ul>
 * Every action needs a reason, locks its row, re-checks the state it was offered for and writes
 * ops_action. There is no bulk action and no wipe.
 */
@Service
public class Anomalies {
    private static final Logger log = LoggerFactory.getLogger(Anomalies.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Campaigns campaigns;
    private final Reservations redis;
    private final ClaimWorker worker;
    private final Compensator compensator;
    private final Reconciler reconciler;
    private final OpsLog ops;

    Anomalies(JdbcTemplate db, PlatformTransactionManager manager, Campaigns campaigns, Reservations redis,
              ClaimWorker worker, Compensator compensator, Reconciler reconciler, OpsLog ops) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.campaigns = campaigns;
        this.redis = redis;
        this.worker = worker;
        this.compensator = compensator;
        this.reconciler = reconciler;
        this.ops = ops;
    }

    public record Anomaly(String category, String disposition, String campaignId, String requestId, String userId,
                          String claimState, String reason, String compensation, Instant since, List<String> actions,
                          String hint) {}

    public record Action(String campaignId, String requestId, String action, String reason) {}

    public record Outcome(String requestId, String action, String before, String after, String result) {}

    static final Map<String, String> DISPOSITION = Map.of(
            "RETRY_EXHAUSTED", "SAFE_RETRY", "COMPENSATION_PENDING", "SAFE_RETRY", "ORPHAN", "SAFE_RETRY",
            "HELD", "DEFERRED", "NEEDS_VERIFY", "MANUAL", "STALE_EPOCH", "MANUAL");

    List<Anomaly> list(long campaign) {
        campaigns.find(campaign).orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "活动不存在"));
        String id = Long.toString(campaign);
        List<Anomaly> out = new ArrayList<>();
        db.query("""
            SELECT request_id,user_id,reason,updated_at FROM claim_request
            WHERE campaign_id=? AND state='RECONCILING' ORDER BY updated_at LIMIT 200
            """, rs -> {
                String reason = rs.getString(3);
                boolean stale = "STALE_EPOCH".equals(reason);
                String category = stale ? "STALE_EPOCH" : "RETRY_EXHAUSTED";
                out.add(new Anomaly(category, DISPOSITION.get(category), id, rs.getString(1), rs.getString(2),
                        "RECONCILING", reason, null, Campaigns.utc(rs, "updated_at"),
                        stale ? List.of("CLOSE") : List.of("RETRY"),
                        stale ? "恢复前受理、恢复后才到达的旧消息：新纪元的 Redis 不含该名额，不能自动发券。关闭后学生可重新领取。"
                              : "多次暂时性失败后停止重试。重试会重新执行幂等发券事务，不会重复发券。"));
            }, campaign);
        db.query("""
            SELECT c.request_id,c.user_id,c.state,c.reason,c.updated_at,r.state FROM claim_compensation c
            LEFT JOIN claim_request r ON r.request_id=c.request_id
            WHERE c.campaign_id=? AND c.state IN ('PENDING','VERIFY','HELD') ORDER BY c.updated_at LIMIT 200
            """, rs -> {
                String state = rs.getString(3);
                String category = switch (state) {
                    case "PENDING" -> "COMPENSATION_PENDING";
                    case "HELD" -> "HELD";
                    default -> "NEEDS_VERIFY";
                };
                out.add(new Anomaly(category, DISPOSITION.get(category), id, rs.getString(1), rs.getString(2),
                        rs.getString(6), rs.getString(4), state, Campaigns.utc(rs, "updated_at"),
                        "PENDING".equals(state) ? List.of("RETRY") : "HELD".equals(state)
                                ? List.of("RETURN", "CLOSE") : List.of("RETURN", "CLOSE", "HOLD"),
                        switch (category) {
                            case "COMPENSATION_PENDING" -> "失败请求的名额待自动退还；重试只执行一次退还脚本。";
                            case "HELD" -> "管理员已暂缓，等待再次核验。";
                            default -> "自动流程无法确认是否应退还：核对后选择退还（仅当 Redis 余量小于数据库剩余）或关闭不退还。";
                        }));
            }, campaign);
        var c = campaigns.find(campaign).orElseThrow();
        if (c.warmedAt() != null) {
            try {
                var report = reconciler.reconcile(campaign);
                for (var item : report.samples().getOrDefault("ORPHAN", List.of()))
                    out.add(new Anomaly("ORPHAN", "SAFE_RETRY", id, item.requestId(), Long.toString(item.userId()),
                            item.state(), "NO_DB_ROW", null, null, List.of("RETRY"),
                            "Redis 已受理，超过宽限期仍无数据库记录，也不在 Stream 或队列中。重试按原 requestId 补投发券事务，"
                                    + "原消息之后到达也只会复用结果。"));
            } catch (RuntimeException unavailable) {
                log.warn("Orphan scan skipped for {}: {}", campaign, unavailable.toString());
            }
        }
        return out;
    }

    /** Compensation rows of a campaign, filterable by state (query page). */
    List<Map<String, Object>> compensations(long campaign, String state) {
        if (state != null && !state.isBlank() && !state.matches("PENDING|DONE|VERIFY|HELD|RESOLVED"))
            throw new ResponseStatusException(BAD_REQUEST, "未知的补偿状态");
        String filter = state == null || state.isBlank() ? "" : " AND state=?";
        Object[] args = filter.isEmpty() ? new Object[]{campaign} : new Object[]{campaign, state};
        return db.query("""
            SELECT request_id,user_id,state,reason,attempts,note,created_at,updated_at FROM claim_compensation
            WHERE campaign_id=?""" + filter + " ORDER BY updated_at DESC LIMIT 200", (rs, n) -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("requestId", rs.getString(1));
                row.put("userId", rs.getString(2));
                row.put("state", rs.getString(3));
                row.put("reason", rs.getString(4));
                row.put("attempts", rs.getInt(5));
                row.put("note", rs.getString(6));
                row.put("createdAt", Campaigns.utc(rs, "created_at"));
                row.put("updatedAt", Campaigns.utc(rs, "updated_at"));
                return row;
            }, args);
    }

    Outcome act(long operator, Action action, String trace) {
        if (action == null || action.action() == null || action.requestId() == null)
            throw new ResponseStatusException(BAD_REQUEST, "请选择异常和操作");
        String why = OpsLog.reason(action.reason());
        long campaign;
        try {
            campaign = Reservations.campaignOf(action.requestId());
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(BAD_REQUEST, "requestId 格式不正确");
        }
        if (action.campaignId() != null && !action.campaignId().equals(Long.toString(campaign)))
            throw new ResponseStatusException(BAD_REQUEST, "requestId 不属于该活动");
        Outcome outcome = switch (action.action()) {
            case "RETRY" -> retry(campaign, action.requestId());
            case "RETURN" -> settle(campaign, action.requestId(), true, why);
            case "CLOSE" -> close(campaign, action.requestId(), why);
            case "HOLD" -> hold(action.requestId(), why);
            default -> throw new ResponseStatusException(BAD_REQUEST, "未知操作");
        };
        ops.record(campaign, action.requestId(), action.action(), operator, why, outcome.before(), outcome.after(),
                outcome.result(), trace);
        return outcome;
    }

    record ClaimRow(long userId, long campusId, String state, String reason, Instant acceptedAt, String trace, int epoch) {}

    private Optional<ClaimRow> claim(String request, boolean lock) {
        return db.query("""
            SELECT user_id,campus_id,state,reason,accepted_at,trace_id,COALESCE(epoch,1) FROM claim_request
            WHERE request_id=?""" + (lock ? " FOR UPDATE" : ""), (rs, n) -> new ClaimRow(rs.getLong(1), rs.getLong(2),
                rs.getString(3), rs.getString(4), Campaigns.utc(rs, "accepted_at"), rs.getString(6), rs.getInt(7)),
                request).stream().findFirst();
    }

    private Outcome retry(long campaign, String request) {
        Optional<ClaimRow> row = claim(request, false);
        if (row.isEmpty()) return orphan(campaign, request);
        if ("RECONCILING".equals(row.get().state()) && "RETRY_EXHAUSTED".equals(row.get().reason())) {
            ClaimRow r = row.get();
            Integer reopened = tx.execute(status -> db.update("""
                UPDATE claim_request SET state='PROCESSING',reason=NULL,updated_at=UTC_TIMESTAMP(3)
                WHERE request_id=? AND state='RECONCILING' AND reason='RETRY_EXHAUSTED'
                """, request));
            if (reopened == null || reopened != 1) throw new ResponseStatusException(CONFLICT, "该请求状态已变化，请刷新");
            var event = new StreamRelay.ClaimEvent(request, ClaimQueue.TYPE, 2, request, campaign, r.userId(), r.campusId(),
                    r.acceptedAt().toEpochMilli(), r.trace(), "manual-retry", r.epoch());
            try {
                ClaimWorker.Result result = worker.applyWithRetry(event);
                return new Outcome(request, "RETRY", "RECONCILING/RETRY_EXHAUSTED", result.name(), "重试完成：" + result);
            } catch (Exception stillFailing) {
                tx.executeWithoutResult(status -> db.update("""
                    UPDATE claim_request SET state='RECONCILING',reason='RETRY_EXHAUSTED',updated_at=UTC_TIMESTAMP(3)
                    WHERE request_id=? AND state='PROCESSING'
                    """, request));
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "重试仍然失败，已恢复为待核对：" + stillFailing.getMessage());
            }
        }
        String comp = db.query("SELECT state FROM claim_compensation WHERE request_id=?", (rs, n) -> rs.getString(1), request)
                .stream().findFirst().orElse(null);
        if ("PENDING".equals(comp)) {
            String next = tx.execute(status -> compensator.once(request));
            if (next == null) throw new ResponseStatusException(CONFLICT, "补偿正在由后台处理，请稍后刷新");
            return new Outcome(request, "RETRY", "PENDING", next.substring(0, next.indexOf(':')), "补偿重试：" + next);
        }
        throw new ResponseStatusException(CONFLICT, "该请求不是可安全重试的异常（当前 " + row.get().state() + "/"
                + Objects.requireNonNullElse(comp, "无补偿") + "）");
    }

    /**
     * Re-feeds a request that Redis admitted but that never reached MySQL. Offered only by the
     * reconciliation (old, not in the Stream, queue drained, no busy worker) and re-checked here.
     * The worker transaction is idempotent per requestId, so a late original message is harmless.
     */
    private Outcome orphan(long campaign, String request) {
        var report = reconciler.reconcile(campaign);
        boolean listed = report.samples().getOrDefault("ORPHAN", List.of()).stream()
                .anyMatch(i -> i.requestId().equals(request));
        if (!listed) throw new ResponseStatusException(CONFLICT, "该请求当前不是疑似丢失状态（可能仍在途或已落库），请刷新");
        Reservations.Pending pending = redis.pending(request);
        Integer epoch = redis.epoch(campaign);
        var c = campaigns.find(campaign).orElseThrow();
        if (pending == null || !"PROCESSING".equals(pending.state()) || epoch == null || epoch != c.epoch())
            throw new ResponseStatusException(CONFLICT, "Redis 记录已变化或纪元不一致，不能补投");
        var event = new StreamRelay.ClaimEvent(request, ClaimQueue.TYPE, 2, request, campaign, pending.userId(),
                c.campusId(), pending.acceptedAt(), request, "manual-orphan", epoch);
        try {
            ClaimWorker.Result result = worker.applyWithRetry(event);
            return new Outcome(request, "RETRY", "ORPHAN", result.name(), "按原 requestId 补投：" + result);
        } catch (Exception failed) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "补投失败，可稍后再试：" + failed.getMessage());
        }
    }

    private record Comp(long userId, String state) {}

    private Comp lockComp(String request) {
        return db.query("SELECT user_id,state FROM claim_compensation WHERE request_id=? FOR UPDATE",
                (rs, n) -> new Comp(rs.getLong(1), rs.getString(2)), request).stream().findFirst().orElse(null);
    }

    private void checkNoVoucher(long campaign, String request, long user) {
        String claim = db.query("SELECT state FROM claim_request WHERE request_id=?", (rs, n) -> rs.getString(1), request)
                .stream().findFirst().orElse(null);
        boolean voucher = !db.query("SELECT 1 FROM voucher WHERE request_id=? OR (campaign_id=? AND user_id=?)",
                (rs, n) -> 1, request, campaign, user).isEmpty();
        if (!"FAILED".equals(claim) || voucher)
            throw new ResponseStatusException(CONFLICT, "该请求已发券或未失败，不能退还名额");
    }

    /** RETURN: the place goes back to Redis stock once, only when Redis is not ahead of MySQL. */
    private Outcome settle(long campaign, String request, boolean giveBack, String why) {
        return tx.execute(status -> {
            Comp comp = lockComp(request);
            if (comp == null || !Set.of("VERIFY", "HELD").contains(comp.state()))
                throw new ResponseStatusException(CONFLICT, "只有待核验或暂缓的补偿可以人工退还");
            checkNoVoucher(campaign, request, comp.userId());
            var c = campaigns.lock(campaign);
            Long stock = redis.stock(campaign);
            if (stock == null) throw new ResponseStatusException(CONFLICT, "Redis 库存键缺失，请先安全恢复");
            if (stock + 1 > c.remaining())
                throw new ResponseStatusException(CONFLICT, "Redis 余量 " + stock + " 已不小于数据库剩余 " + c.remaining()
                        + "，退还会让 Redis 超卖。请选择关闭不退还");
            String result = redis.compensate(campaign, comp.userId(), request);
            if (!Set.of("RETURNED", "ALREADY").contains(result))
                throw new ResponseStatusException(CONFLICT, "Redis 拒绝退还：" + result + "，可选择关闭不退还");
            db.update("""
                UPDATE claim_compensation SET state='DONE',attempts=attempts+1,note=?,updated_at=UTC_TIMESTAMP(3)
                WHERE request_id=?
                """, cut("RETURN: " + why), request);
            return new Outcome(request, "RETURN", comp.state(), "DONE", result);
        });
    }

    /** CLOSE: frees the mapping without returning the place, or closes a stale-epoch claim. */
    private Outcome close(long campaign, String request, String why) {
        return tx.execute(status -> {
            ClaimRow claim = claim(request, true).orElse(null);
            if (claim != null && "RECONCILING".equals(claim.state()) && "STALE_EPOCH".equals(claim.reason())) {
                db.update("""
                    UPDATE claim_request SET state='FAILED',reason='MANUAL_CLOSED',updated_at=UTC_TIMESTAMP(3)
                    WHERE request_id=? AND state='RECONCILING'
                    """, request);
                db.update("""
                    INSERT IGNORE INTO campaign_event(campaign_id,request_id,type,detail,trace_id,created_at)
                    VALUES(?,?,'CLAIM_CLOSED',?,?,UTC_TIMESTAMP(3))
                    """, campaign, request, "stale epoch closed", request);
                return new Outcome(request, "CLOSE", "RECONCILING/STALE_EPOCH", "FAILED/MANUAL_CLOSED", "旧纪元请求已关闭");
            }
            Comp comp = lockComp(request);
            if (comp == null || !Set.of("VERIFY", "HELD").contains(comp.state()))
                throw new ResponseStatusException(CONFLICT, "只有待核验、暂缓或旧纪元的异常可以关闭");
            checkNoVoucher(campaign, request, comp.userId());
            String result = redis.release(campaign, comp.userId(), request);
            if (!Set.of("RELEASED", "ALREADY", "NOT_HELD").contains(result))
                throw new ResponseStatusException(CONFLICT, "Redis 拒绝关闭：" + result);
            db.update("""
                UPDATE claim_compensation SET state='RESOLVED',attempts=attempts+1,note=?,updated_at=UTC_TIMESTAMP(3)
                WHERE request_id=?
                """, cut("CLOSE: " + why), request);
            return new Outcome(request, "CLOSE", comp.state(), "RESOLVED", result);
        });
    }

    private Outcome hold(String request, String why) {
        return tx.execute(status -> {
            Comp comp = lockComp(request);
            if (comp == null || !"VERIFY".equals(comp.state()))
                throw new ResponseStatusException(CONFLICT, "只有待核验的补偿可以暂缓");
            db.update("UPDATE claim_compensation SET state='HELD',note=?,updated_at=UTC_TIMESTAMP(3) WHERE request_id=?",
                    cut("HOLD: " + why), request);
            return new Outcome(request, "HOLD", "VERIFY", "HELD", "已暂缓");
        });
    }

    private static String cut(String note) {
        return note.length() > 200 ? note.substring(0, 200) : note;
    }
}
