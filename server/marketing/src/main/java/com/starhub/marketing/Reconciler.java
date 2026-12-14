package com.starhub.marketing;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/**
 * Read-only reconciliation of one campaign between MySQL (the ledger), Redis (admission) and the
 * relay pipeline (Stream, RabbitMQ, workers). It never repairs anything: it explains the difference
 * between the MySQL remaining stock and the Redis counter request by request, deduplicated by
 * requestId, so a request that is both in the Stream and in RabbitMQ is counted once.
 * <pre>
 * MySQL:  total = remaining + issued, issued = available + redeemed + expired-unredeemed
 * Redis:  stock + holders + released = total            (Lua invariant)
 * diff  = MySQL remaining - Redis stock = holders + released - issued
 *       = inFlight + orphan + pendingCompensation + needsVerify + held + reconciling + staleMapping
 *         + released - dbOnlyHolders                    (anything else is unexplained)
 * </pre>
 * Requests younger than the grace period, in the Stream or possibly in RabbitMQ are in flight, never
 * lost. Only an old request that MySQL does not know, that is nowhere in the Stream and while the
 * queue is empty and no worker is busy is reported as ORPHAN (suspected lost after 202).
 */
@Component
public class Reconciler {
    private static final Logger log = LoggerFactory.getLogger(Reconciler.class);
    static final int SAMPLES = 20;
    static final long BUSY_FRESH_MS = 120_000;
    private final JdbcTemplate db;
    private final Campaigns campaigns;
    private final Reservations redis;
    private final StringRedisTemplate template;
    private final ClaimQueue queue;
    private final ObjectMapper json;
    private final long graceMs;
    private final long storeEveryMs;
    private final boolean scheduled;

    Reconciler(JdbcTemplate db, Campaigns campaigns, Reservations redis, StringRedisTemplate template, ClaimQueue queue,
               ObjectMapper json, @Value("${starhub.marketing.reconcile.grace-ms:120000}") long graceMs,
               @Value("${starhub.marketing.reconcile.store-every-ms:600000}") long storeEveryMs,
               @Value("${starhub.marketing.reconcile.enabled:true}") boolean scheduled) {
        this.db = db;
        this.campaigns = campaigns;
        this.redis = redis;
        this.template = template;
        this.queue = queue;
        this.json = json;
        this.graceMs = graceMs;
        this.storeEveryMs = storeEveryMs;
        this.scheduled = scheduled;
    }

    // ---------------------------------------------------------------- inputs

    record DbClaim(String requestId, long userId, String state, String reason, String compensation, Instant acceptedAt) {}

    record DbFacts(long issued, long redeemed, long expiredUnredeemed, long available, long redemptions,
                   long redeemedWithoutRecord, long recordWithoutRedeemed, long distinctHolders,
                   Map<Long, String> voucherHolders, Map<String, DbClaim> claims, Map<String, Long> claimStates,
                   Map<String, Long> compensationStates) {}

    record RedisFacts(boolean metaPresent, boolean stockPresent, boolean badType, Long stock, Integer epoch, String paused,
                      long released, Map<Long, String> holders, Map<String, Reservations.Pending> requests) {}

    record Pipeline(boolean streamExists, long streamLength, long streamPending, long streamUndelivered,
                    Set<String> streamRequests, ClaimQueue.QueueStats queue, long busyWorkers, boolean workersKnown) {
        /** True when RabbitMQ or a worker may still hold a message whose requestId we cannot see. */
        boolean queueMayHoldWork() {
            if (queue.ready() != 0) return true;
            if (queue.unacked() != null) return queue.unacked() > 0;
            return !workersKnown || busyWorkers > 0;
        }
    }

    // ---------------------------------------------------------------- output

    public record Problem(String code, String severity, String message) {}

    public record Item(String requestId, long userId, String category, String state, String reason, Long ageMs) {}

    public record Report(Instant sampledAt, Map<String, Object> campaign, Map<String, Object> mysql,
                         Map<String, Object> redis, Map<String, Object> pipeline, Map<String, Long> requests,
                         Map<String, Object> difference, List<Problem> problems, boolean ok,
                         Map<String, List<Item>> samples, List<String> notes) {
        boolean blocking() {
            return problems.stream().anyMatch(p -> "BLOCKING".equals(p.severity()));
        }
    }

    static final List<String> CATEGORIES = List.of("SETTLED", "IN_FLIGHT", "ORPHAN", "PENDING_COMPENSATION",
            "NEEDS_VERIFY", "HELD", "RECONCILING", "STALE_MAPPING", "MISMATCH_HOLDER", "DB_ONLY_HOLDER");

    /**
     * Pure classification, unit-tested without infrastructure. {@code now} and the grace period decide
     * whether an unknown request is still in flight.
     */
    static Report analyze(Campaigns.Campaign c, DbFacts d, RedisFacts r, Pipeline p, Instant now, long graceMs) {
        Map<String, Long> counts = new LinkedHashMap<>();
        CATEGORIES.forEach(k -> counts.put(k, 0L));
        Map<String, List<Item>> samples = new LinkedHashMap<>();
        List<Problem> problems = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        boolean warmed = c.warmedAt() != null;

        java.util.function.BiConsumer<String, Item> add = (category, item) -> {
            counts.merge(category, 1L, Long::sum);
            if (!"SETTLED".equals(category)) {
                var list = samples.computeIfAbsent(category, k -> new ArrayList<>());
                if (list.size() < SAMPLES) list.add(item);
            }
        };
        for (var e : r.holders().entrySet()) {
            long user = e.getKey();
            String request = e.getValue();
            String held = d.voucherHolders().get(user);
            DbClaim claim = d.claims().get(request);
            Reservations.Pending pending = r.requests().get(request);
            Long age = pending != null && pending.acceptedAt() > 0 ? now.toEpochMilli() - pending.acceptedAt()
                    : claim != null && claim.acceptedAt() != null ? now.toEpochMilli() - claim.acceptedAt().toEpochMilli() : null;
            String state = claim != null ? claim.state() : pending != null ? pending.state() : "UNKNOWN";
            String reason = claim != null ? claim.reason() : null;
            Item item = new Item(request, user, null, state, reason, age);
            String category;
            if (held != null) category = held.equals(request) ? "SETTLED" : "MISMATCH_HOLDER";
            else if (claim == null) {
                boolean young = age == null || age < graceMs;
                category = young || p.streamRequests().contains(request) || p.queueMayHoldWork() ? "IN_FLIGHT" : "ORPHAN";
            } else category = switch (claim.state()) {
                case "PROCESSING" -> "IN_FLIGHT";
                case "RECONCILING" -> "RECONCILING";
                case "SUCCEEDED" -> "MISMATCH_HOLDER";
                default -> switch (String.valueOf(claim.compensation())) {
                    case "PENDING" -> "PENDING_COMPENSATION";
                    case "VERIFY" -> "NEEDS_VERIFY";
                    case "HELD" -> "HELD";
                    default -> "STALE_MAPPING";
                };
            };
            add.accept(category, new Item(item.requestId(), user, category, state, reason, age));
        }
        Set<Long> redisUsers = r.holders().keySet();
        if (warmed && r.metaPresent()) {
            for (var e : d.voucherHolders().entrySet()) {
                if (!redisUsers.contains(e.getKey()))
                    add.accept("DB_ONLY_HOLDER", new Item(e.getValue(), e.getKey(), "DB_ONLY_HOLDER", "SUCCEEDED", null, null));
            }
        }

        long remaining = c.remaining();
        long total = c.total();
        Map<String, Object> mysql = new LinkedHashMap<>();
        mysql.put("total", total);
        mysql.put("remaining", remaining);
        mysql.put("issued", d.issued());
        mysql.put("available", d.available());
        mysql.put("redeemed", d.redeemed());
        mysql.put("expiredUnredeemed", d.expiredUnredeemed());
        mysql.put("redemptionRecords", d.redemptions());
        mysql.put("distinctHolders", d.distinctHolders());
        mysql.put("epoch", c.epoch());
        mysql.put("claims", d.claimStates());
        mysql.put("compensation", d.compensationStates());
        boolean balance = total == remaining + d.issued();
        mysql.put("balanceOk", balance);
        if (!balance) problems.add(new Problem("DB_BALANCE", "BLOCKING",
                "数据库总名额 " + total + " ≠ 剩余 " + remaining + " + 已发 " + d.issued()));
        if (d.issued() != d.available() + d.redeemed() + d.expiredUnredeemed())
            problems.add(new Problem("VOUCHER_STATE", "ERROR", "券状态合计与已发数量不一致"));
        if (d.redeemed() != d.redemptions() || d.redeemedWithoutRecord() > 0 || d.recordWithoutRedeemed() > 0)
            problems.add(new Problem("REDEMPTION_MISMATCH", "ERROR", "已核销券 " + d.redeemed() + " 与核销流水 "
                    + d.redemptions() + " 未逐笔对应（缺流水 " + d.redeemedWithoutRecord() + "，多流水 "
                    + d.recordWithoutRedeemed() + "）"));
        if (d.distinctHolders() != d.issued())
            problems.add(new Problem("DUPLICATE_HOLDER", "ERROR", "同一用户持有多张本活动的券"));

        Map<String, Object> redisView = new LinkedHashMap<>();
        Map<String, Object> difference = new LinkedHashMap<>();
        redisView.put("metaPresent", r.metaPresent());
        redisView.put("stockPresent", r.stockPresent());
        redisView.put("stock", r.stock());
        redisView.put("holders", (long) r.holders().size());
        redisView.put("released", r.released());
        redisView.put("epoch", r.epoch());
        redisView.put("paused", r.paused());
        long lost = r.requests().values().stream().filter(x -> "LOST".equals(x.state())).count();
        redisView.put("lostInRecovery", lost);
        if (!warmed) {
            notes.add("活动尚未预热，没有 Redis 数据可比对。");
        } else if (r.badType()) {
            problems.add(new Problem("REDIS_BAD_TYPE", "BLOCKING", "Redis 键类型异常"));
        } else if (!r.metaPresent() || !r.stockPresent() || r.stock() == null) {
            problems.add(new Problem("REDIS_KEYS_MISSING", "BLOCKING",
                    "Redis 元数据或库存键缺失，需暂停并走安全恢复，不能直接按初始库存重建"));
        } else {
            long stock = r.stock();
            boolean internal = stock + r.holders().size() + r.released() == total;
            redisView.put("internalOk", internal);
            if (!internal) problems.add(new Problem("REDIS_INTERNAL", "BLOCKING", "Redis 余量 " + stock + " + 占位 "
                    + r.holders().size() + " + 已关闭 " + r.released() + " ≠ 总名额 " + total));
            if (r.epoch() != null && r.epoch() != c.epoch())
                problems.add(new Problem("EPOCH_MISMATCH", "BLOCKING", "Redis 恢复纪元 " + r.epoch() + " ≠ 数据库 " + c.epoch()));
            if (stock > remaining)
                problems.add(new Problem("REDIS_OVERSTATED", "BLOCKING", "Redis 余量 " + stock + " 大于数据库剩余 "
                        + remaining + "，继续受理会导致数据库发券失败"));
            long diff = remaining - stock;
            long explained = counts.get("IN_FLIGHT") + counts.get("ORPHAN") + counts.get("PENDING_COMPENSATION")
                    + counts.get("NEEDS_VERIFY") + counts.get("HELD") + counts.get("RECONCILING")
                    + counts.get("STALE_MAPPING") + r.released() - counts.get("DB_ONLY_HOLDER");
            difference.put("mysqlRemainingMinusRedisStock", diff);
            difference.put("inFlight", counts.get("IN_FLIGHT"));
            difference.put("orphan", counts.get("ORPHAN"));
            difference.put("pendingCompensation", counts.get("PENDING_COMPENSATION"));
            difference.put("needsVerify", counts.get("NEEDS_VERIFY") + counts.get("HELD"));
            difference.put("reconciling", counts.get("RECONCILING"));
            difference.put("staleMapping", counts.get("STALE_MAPPING"));
            difference.put("releasedWithoutReturn", r.released());
            difference.put("dbOnlyHolders", -counts.get("DB_ONLY_HOLDER"));
            difference.put("unexplained", diff - explained);
            if (diff != explained) problems.add(new Problem("UNEXPLAINED_DIFF", "BLOCKING",
                    "库存差异 " + diff + " 中有 " + (diff - explained) + " 无法按请求解释"));
        }
        if (counts.get("DB_ONLY_HOLDER") > 0) problems.add(new Problem("DB_ONLY_HOLDER", "BLOCKING",
                counts.get("DB_ONLY_HOLDER") + " 名持券用户不在 Redis 占位中，恢复受理前需安全恢复"));
        if (counts.get("MISMATCH_HOLDER") > 0) problems.add(new Problem("MISMATCH_HOLDER", "ERROR",
                counts.get("MISMATCH_HOLDER") + " 个 Redis 占位与数据库持券请求不一致"));
        if (counts.get("ORPHAN") > 0) problems.add(new Problem("ORPHAN", "ERROR", counts.get("ORPHAN")
                + " 个已受理请求超过 " + graceMs / 1000 + " 秒仍无数据库记录，且不在 Stream 或队列中，疑似丢失，可在异常列表中重试"));
        if (counts.get("STALE_MAPPING") > 0) problems.add(new Problem("STALE_MAPPING", "WARN",
                counts.get("STALE_MAPPING") + " 个失败请求仍占着 Redis 名额"));
        if (counts.get("NEEDS_VERIFY") + counts.get("HELD") > 0) problems.add(new Problem("NEEDS_VERIFY", "WARN",
                (counts.get("NEEDS_VERIFY") + counts.get("HELD")) + " 个请求需要人工核验"));
        if (counts.get("RECONCILING") > 0) problems.add(new Problem("RECONCILING", "WARN",
                counts.get("RECONCILING") + " 个请求结果未定"));

        Map<String, Object> pipeline = new LinkedHashMap<>();
        pipeline.put("streamLength", p.streamLength());
        pipeline.put("streamPending", p.streamPending());
        pipeline.put("streamUndelivered", p.streamUndelivered());
        pipeline.put("queueReady", p.queue().ready());
        pipeline.put("queueUnacked", p.queue().unacked());
        pipeline.put("queueSource", p.queue().source());
        pipeline.put("queueScope", "starhub.marketing.claims 由全部活动共享，队列数字不能归属到本活动");
        pipeline.put("busyWorkers", p.workersKnown() ? p.busyWorkers() : null);
        if (p.queue().unacked() == null)
            notes.add("未配置 RabbitMQ 管理接口：unacked 由消费者在 Redis 中的 BUSY 标记推断。");
        notes.add("在途按 requestId 去重：同一请求同时出现在 Stream 和 RabbitMQ 只计一次；正常处理中的请求在 "
                + graceMs / 1000 + " 秒宽限期内不会被判为丢失。");

        Map<String, Object> campaign = new LinkedHashMap<>();
        campaign.put("id", Long.toString(c.id()));
        campaign.put("title", c.title());
        campaign.put("state", c.state());
        campaign.put("pausedReason", c.pausedReason());
        campaign.put("total", total);
        boolean ok = problems.stream().noneMatch(x -> !"WARN".equals(x.severity()) && !"INFO".equals(x.severity()));
        return new Report(now, campaign, mysql, redisView, pipeline, counts, difference, problems, ok, samples, notes);
    }

    // ---------------------------------------------------------------- collection

    DbFacts dbFacts(long id) {
        var row = db.queryForMap("""
            SELECT (SELECT COUNT(*) FROM voucher WHERE campaign_id=?) AS issued,
                   (SELECT COUNT(*) FROM voucher WHERE campaign_id=? AND state='REDEEMED') AS redeemed,
                   (SELECT COUNT(*) FROM voucher WHERE campaign_id=? AND state='ISSUED' AND expires_at<=UTC_TIMESTAMP(3)) AS expired,
                   (SELECT COUNT(*) FROM voucher WHERE campaign_id=? AND state='ISSUED' AND expires_at>UTC_TIMESTAMP(3)) AS available,
                   (SELECT COUNT(*) FROM voucher_redemption WHERE campaign_id=?) AS redemptions,
                   (SELECT COUNT(*) FROM voucher v LEFT JOIN voucher_redemption r ON r.voucher_id=v.id
                      WHERE v.campaign_id=? AND v.state='REDEEMED' AND r.id IS NULL) AS missing_record,
                   (SELECT COUNT(*) FROM voucher_redemption r LEFT JOIN voucher v ON v.id=r.voucher_id
                      WHERE r.campaign_id=? AND (v.id IS NULL OR v.state<>'REDEEMED')) AS extra_record,
                   (SELECT COUNT(DISTINCT user_id) FROM voucher WHERE campaign_id=?) AS holders
            """, id, id, id, id, id, id, id, id);
        Map<Long, String> holders = new HashMap<>();
        db.query("SELECT user_id,request_id FROM voucher WHERE campaign_id=?",
                rs -> { holders.put(rs.getLong(1), rs.getString(2)); }, id);
        Map<String, DbClaim> claims = new HashMap<>();
        db.query("""
            SELECT r.request_id,r.user_id,r.state,r.reason,c.state AS comp,r.accepted_at FROM claim_request r
            LEFT JOIN claim_compensation c ON c.request_id=r.request_id WHERE r.campaign_id=?
            """, rs -> {
                claims.put(rs.getString(1), new DbClaim(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), Campaigns.utc(rs, "accepted_at")));
            }, id);
        Map<String, Long> claimStates = new TreeMap<>();
        claims.values().forEach(c -> claimStates.merge(c.state(), 1L, Long::sum));
        Map<String, Long> compStates = new TreeMap<>();
        db.query("SELECT state,COUNT(*) FROM claim_compensation WHERE campaign_id=? GROUP BY state",
                rs -> { compStates.put(rs.getString(1), rs.getLong(2)); }, id);
        return new DbFacts(num(row, "issued"), num(row, "redeemed"), num(row, "expired"), num(row, "available"),
                num(row, "redemptions"), num(row, "missing_record"), num(row, "extra_record"), num(row, "holders"),
                holders, claims, claimStates, compStates);
    }

    private static long num(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) v = row.get(key.toUpperCase(Locale.ROOT));
        return v == null ? 0 : ((Number) v).longValue();
    }

    RedisFacts redisFacts(long id) {
        String metaType = redis.type(Reservations.key(id, "meta"));
        String stockType = redis.type(Reservations.key(id, "stock"));
        boolean bad = (!"none".equals(metaType) && !"hash".equals(metaType))
                || (!"none".equals(stockType) && !"string".equals(stockType));
        return new RedisFacts("hash".equals(metaType), "string".equals(stockType), bad, redis.stock(id),
                redis.epoch(id), redis.paused(id), Math.max(0, redis.released(id)), redis.holders(id), redis.requests(id));
    }

    Pipeline pipeline(long id) {
        var stream = redis.streamState(id, 20_000);
        long busy = 0;
        boolean known = true;
        try {
            long now = System.currentTimeMillis();
            for (String marker : redis.workers().values()) {
                String[] parts = marker.split("\\|");
                if (parts.length == 2 && "BUSY".equals(parts[0]) && now - Long.parseLong(parts[1]) < BUSY_FRESH_MS) busy++;
            }
        } catch (RuntimeException unreadable) {
            known = false;
        }
        return new Pipeline(stream.exists(), stream.length(), stream.pending(), stream.undelivered(),
                stream.inFlightRequests(), queue.stats(), busy, known);
    }

    /** Samples Redis and the pipeline first, then MySQL: a request settling in between is seen as settled. */
    Report reconcile(long id) {
        Campaigns.Campaign before = campaigns.find(id).orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "活动不存在"));
        RedisFacts r = before.warmedAt() == null
                ? new RedisFacts(false, false, false, null, null, null, 0, Map.of(), Map.of()) : redisFacts(id);
        Pipeline p = before.warmedAt() == null
                ? new Pipeline(false, 0, 0, 0, Set.of(), new ClaimQueue.QueueStats(0, 0L, 0, "SKIPPED"), 0, true)
                : pipeline(id);
        Campaigns.Campaign c = campaigns.find(id).orElseThrow();
        DbFacts d = dbFacts(id);
        return analyze(c, d, r, p, campaigns.now(), graceMs);
    }

    record Run(String id, String campaignId, String trigger, Long operatorId, Instant sampledAt, boolean ok,
               String problems, Object report) {}

    Report runAndStore(long id, String trigger, Long operator) {
        Report report = reconcile(id);
        store(id, trigger, operator, report);
        return report;
    }

    private void store(long id, String trigger, Long operator, Report report) {
        String codes = String.join(",", report.problems().stream().map(Problem::code).toList());
        db.update("""
            INSERT INTO reconcile_run(campaign_id,trigger_type,operator_id,sampled_at,ok,problems,report,created_at)
            VALUES(?,?,?,?,?,?,?,UTC_TIMESTAMP(3))
            """, id, trigger, operator, Campaigns.db(report.sampledAt()), report.ok(),
                codes.length() > 500 ? codes.substring(0, 500) : codes, json.writeValueAsString(report));
    }

    List<Run> runs(long id, int limit) {
        return db.query("""
            SELECT id,campaign_id,trigger_type,operator_id,sampled_at,ok,problems,report FROM reconcile_run
            WHERE campaign_id=? ORDER BY id DESC LIMIT ?
            """, (rs, n) -> new Run(rs.getString(1), rs.getString(2), rs.getString(3),
                (Long) rs.getObject(4, Long.class), Campaigns.utc(rs, "sampled_at"), rs.getBoolean(6), rs.getString(7),
                json.readTree(rs.getString(8))), id, Math.max(1, Math.min(limit, 100)));
    }

    /**
     * Scheduled, read-only reconciliation of every recently warmed campaign. One instance per campaign
     * and round (Redis lock); a snapshot is stored when the problems change or every store-every-ms.
     */
    @Scheduled(fixedDelayString = "${starhub.marketing.reconcile.ms:60000}", initialDelay = 15000)
    void scheduled() {
        if (!scheduled) return;
        try {
            for (long id : campaigns.streaming()) {
                Boolean mine = template.opsForValue().setIfAbsent("starhub:mkt:{" + id + "}:reconcile-lock", "1",
                        Duration.ofSeconds(30));
                if (!Boolean.TRUE.equals(mine)) continue;
                Report report = reconcile(id);
                var last = db.query("""
                    SELECT problems,created_at FROM reconcile_run WHERE campaign_id=? AND trigger_type='SCHEDULED'
                    ORDER BY id DESC LIMIT 1
                    """, (rs, n) -> Map.entry(rs.getString(1), Campaigns.utc(rs, "created_at")), id);
                String codes = String.join(",", report.problems().stream().map(Problem::code).toList());
                boolean changed = last.isEmpty() || !last.getFirst().getKey().equals(codes)
                        || Duration.between(last.getFirst().getValue(), report.sampledAt()).toMillis() >= storeEveryMs;
                if (changed) store(id, "SCHEDULED", null, report);
                if (!report.ok()) log.warn("Reconciliation of campaign {}: {}", id, codes);
            }
        } catch (DataAccessException | IllegalStateException ex) {
            log.warn("Scheduled reconciliation failed: {}", ex.toString());
        } catch (RuntimeException ex) {
            log.warn("Scheduled reconciliation failed: {}", ex.toString());
        }
    }
}
