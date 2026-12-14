package com.starhub.marketing;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * Campaign data and administrator commands. State machine DRAFT → READY → LIVE → ENDED:
 * <ul>
 * <li>DRAFT → READY: explicit warm-up (stock loaded into Redis).</li>
 * <li>READY → LIVE: automatic once start_at has passed (lifecycle job, every second).</li>
 * <li>READY/LIVE → ENDED: automatic once end_at has passed.</li>
 * </ul>
 * Admission itself always compares Redis server time with the warmed start/end, so the DB state
 * is for display and never needs to be exact to the millisecond. Only DRAFT can be edited.
 */
@Service
public class Campaigns {
    private static final Logger log = LoggerFactory.getLogger(Campaigns.class);
    static final Duration KEY_GRACE = Duration.ofDays(7);
    static final int MAX_TOTAL = 100_000;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Reservations redis;
    private final ClaimQueue queue;
    private final boolean lifecycle;

    Campaigns(JdbcTemplate db, PlatformTransactionManager manager, Reservations redis, ClaimQueue queue,
              @Value("${starhub.marketing.lifecycle.enabled:true}") boolean lifecycle) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.redis = redis;
        this.queue = queue;
        this.lifecycle = lifecycle;
    }

    public record Campaign(long id, long shopId, String shopName, long campusId, String timezone, String title,
                           String description, Instant startAt, Instant endAt, Instant voucherExpiresAt,
                           int total, int remaining, String state, String pausedReason, int version, Instant warmedAt,
                           int epoch) {
        /** V0.7 shape (epoch 1), kept for callers that build campaigns in memory. */
        public Campaign(long id, long shopId, String shopName, long campusId, String timezone, String title,
                        String description, Instant startAt, Instant endAt, Instant voucherExpiresAt, int total,
                        int remaining, String state, String pausedReason, int version, Instant warmedAt) {
            this(id, shopId, shopName, campusId, timezone, title, description, startAt, endAt, voucherExpiresAt,
                    total, remaining, state, pausedReason, version, warmedAt, 1);
        }
    }

    public record Shop(String id, long campusId, String name, String timezone) {}

    public record Form(Long shopId, String title, String description, String startAt, String endAt,
                       String voucherExpiresAt, Integer total, Integer version) {}

    record Window(Instant start, Instant end, Instant expires) {}

    static Instant utc(ResultSet rs, String column) throws SQLException {
        LocalDateTime value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    static LocalDateTime db(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static final String SELECT = """
        SELECT c.*, s.name AS shop_name, s.timezone FROM campaign c JOIN shop s ON s.id=c.shop_id
        """;

    static Campaign map(ResultSet rs, int row) throws SQLException {
        return new Campaign(rs.getLong("id"), rs.getLong("shop_id"), rs.getString("shop_name"), rs.getLong("campus_id"),
                rs.getString("timezone"), rs.getString("title"), rs.getString("description"), utc(rs, "start_at"),
                utc(rs, "end_at"), utc(rs, "voucher_expires_at"), rs.getInt("total"), rs.getInt("remaining"),
                rs.getString("state"), rs.getString("paused_reason"), rs.getInt("version"), utc(rs, "warmed_at"),
                rs.getInt("epoch"));
    }

    Optional<Campaign> find(long id) {
        return db.query(SELECT + " WHERE c.id=?", Campaigns::map, id).stream().findFirst();
    }

    Campaign lock(long id) {
        var rows = db.query(SELECT + " WHERE c.id=? FOR UPDATE", Campaigns::map, id);
        if (rows.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "活动不存在");
        return rows.getFirst();
    }

    List<Campaign> visible(long campus) {
        return db.query(SELECT + """
            WHERE c.campus_id=? AND c.state IN ('READY','LIVE','ENDED')
              AND c.end_at > UTC_TIMESTAMP(3) - INTERVAL 7 DAY
            ORDER BY c.start_at DESC, c.id DESC LIMIT 50
            """, Campaigns::map, campus);
    }

    List<Campaign> all() {
        return db.query(SELECT + " ORDER BY c.created_at DESC, c.id DESC LIMIT 200", Campaigns::map);
    }

    /** Warmed campaigns whose stream may still carry events. */
    List<Long> streaming() {
        return db.queryForList("""
            SELECT id FROM campaign WHERE warmed_at IS NOT NULL AND end_at > UTC_TIMESTAMP(3) - INTERVAL 1 DAY
            ORDER BY id
            """, Long.class);
    }

    List<Shop> shops() {
        return db.query("SELECT id,campus_id,name,timezone FROM shop WHERE state='ACTIVE' ORDER BY campus_id,id",
                (rs, n) -> new Shop(rs.getString("id"), rs.getLong("campus_id"), rs.getString("name"),
                        rs.getString("timezone")));
    }

    static Instant instant(String text, String label) {
        if (text == null || text.isBlank()) throw new ResponseStatusException(BAD_REQUEST, "请填写" + label);
        try {
            return Instant.parse(text.strip()).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        } catch (DateTimeException invalid) {
            throw new ResponseStatusException(BAD_REQUEST, label + "格式应为 UTC ISO-8601");
        }
    }

    /** Pure validation shared by create and edit. {@code now} comes from the database clock. */
    static Window validate(Form form, Instant now) {
        String title = form.title() == null ? "" : form.title().strip();
        if (title.isEmpty() || title.length() > 60) throw new ResponseStatusException(BAD_REQUEST, "标题需为 1～60 字");
        if (form.description() != null && form.description().strip().length() > 300)
            throw new ResponseStatusException(BAD_REQUEST, "说明最多 300 字");
        if (form.total() == null || form.total() <= 0 || form.total() > MAX_TOTAL)
            throw new ResponseStatusException(BAD_REQUEST, "库存需为 1～" + MAX_TOTAL + " 的正整数");
        Instant start = instant(form.startAt(), "开始时间"), end = instant(form.endAt(), "结束时间");
        Instant expires = instant(form.voucherExpiresAt(), "券有效期");
        if (!end.isAfter(start)) throw new ResponseStatusException(BAD_REQUEST, "结束时间必须晚于开始时间");
        if (Duration.between(start, end).compareTo(Duration.ofDays(31)) > 0)
            throw new ResponseStatusException(BAD_REQUEST, "活动时长不能超过 31 天");
        if (!end.isAfter(now)) throw new ResponseStatusException(BAD_REQUEST, "结束时间必须晚于当前时间");
        if (expires.isBefore(end)) throw new ResponseStatusException(BAD_REQUEST, "券有效期不能早于活动结束时间");
        if (Duration.between(end, expires).compareTo(Duration.ofDays(366)) > 0)
            throw new ResponseStatusException(BAD_REQUEST, "券有效期最长为活动结束后一年");
        return new Window(start, end, expires);
    }

    Instant now() {
        return db.queryForObject("SELECT UTC_TIMESTAMP(3)", LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private Shop shop(Long id) {
        if (id == null) throw new ResponseStatusException(BAD_REQUEST, "请选择门店");
        return db.query("SELECT id,campus_id,name,timezone FROM shop WHERE id=? AND state='ACTIVE'",
                (rs, n) -> new Shop(rs.getString("id"), rs.getLong("campus_id"), rs.getString("name"),
                        rs.getString("timezone")), id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(BAD_REQUEST, "门店不存在或已停用"));
    }

    void event(long campaign, String type, long operator, String detail, String trace) {
        db.update("""
            INSERT INTO campaign_event(campaign_id,type,operator_id,detail,trace_id,created_at)
            VALUES(?,?,?,?,?,UTC_TIMESTAMP(3))
            """, campaign, type, operator, detail.length() > 500 ? detail.substring(0, 500) : detail, trace);
    }

    Campaign create(long operator, Form form, String trace) {
        return tx.execute(status -> {
            Shop shop = shop(form.shopId());
            Window w = validate(form, now());
            long id = ThreadLocalRandom.current().nextLong(1_000_000, 9_000_000_000_000L);
            db.update("""
                INSERT INTO campaign(id,shop_id,campus_id,title,description,start_at,end_at,voucher_expires_at,
                    total,remaining,state,version,created_by,updated_by,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,'DRAFT',1,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, id, Long.parseLong(shop.id()), shop.campusId(), form.title().strip(),
                    form.description() == null ? "" : form.description().strip(), db(w.start()), db(w.end()),
                    db(w.expires()), form.total(), form.total(), operator, operator);
            event(id, "CREATED", operator, "total=" + form.total(), trace);
            return find(id).orElseThrow();
        });
    }

    Campaign edit(long operator, long id, Form form, String trace) {
        return tx.execute(status -> {
            Campaign current = lock(id);
            if (!"DRAFT".equals(current.state()))
                throw new ResponseStatusException(CONFLICT, "只有草稿可以编辑，预热后的活动不能修改");
            if (form.version() == null || form.version() != current.version())
                throw new ResponseStatusException(CONFLICT, "活动已被修改，请刷新后重试");
            Shop shop = shop(form.shopId());
            Window w = validate(form, now());
            db.update("""
                UPDATE campaign SET shop_id=?,campus_id=?,title=?,description=?,start_at=?,end_at=?,
                    voucher_expires_at=?,total=?,remaining=?,version=version+1,updated_by=?,updated_at=UTC_TIMESTAMP(3)
                WHERE id=? AND state='DRAFT' AND version=?
                """, Long.parseLong(shop.id()), shop.campusId(), form.title().strip(),
                    form.description() == null ? "" : form.description().strip(), db(w.start()), db(w.end()),
                    db(w.expires()), form.total(), form.total(), operator, id, current.version());
            event(id, "EDITED", operator, "total=" + form.total(), trace);
            return find(id).orElseThrow();
        });
    }

    static long expireAt(Campaign c) {
        return c.endAt().plus(KEY_GRACE).toEpochMilli();
    }

    /**
     * Loads stock into Redis and moves DRAFT to READY. The row lock serializes concurrent warm-ups;
     * the Lua script independently refuses to overwrite an existing counter.
     */
    Campaign warmup(long operator, long id, String trace) {
        return tx.execute(status -> {
            Campaign c = lock(id);
            if ("ENDED".equals(c.state())) throw new ResponseStatusException(CONFLICT, "活动已结束，不能预热");
            if (!now().isBefore(c.endAt())) throw new ResponseStatusException(CONFLICT, "活动已过结束时间");
            String result = redis.warmup(c, expireAt(c), c.warmedAt() == null);
            switch (result) {
                case "CREATED", "KEPT" -> { }
                case "NEEDS_RECOVERY" -> {
                    pauseRow(id, "REDIS_KEYS_MISSING");
                    throw new ResponseStatusException(CONFLICT, "Redis 库存键已丢失，活动已暂停，请先诊断并执行安全恢复");
                }
                default -> throw new ResponseStatusException(CONFLICT, "Redis 键类型异常：" + result);
            }
            if (c.warmedAt() == null) {
                db.update("""
                    UPDATE campaign SET state=CASE WHEN state='DRAFT' THEN 'READY' ELSE state END,warmed_at=UTC_TIMESTAMP(3),
                        version=version+1,updated_by=?,updated_at=UTC_TIMESTAMP(3) WHERE id=?
                    """, operator, id);
            }
            event(id, "WARMUP_" + result, operator, "stock=" + c.remaining(), trace);
            return find(id).orElseThrow();
        });
    }

    private void pauseRow(long id, String reason) {
        db.update("UPDATE campaign SET paused_reason=?,updated_at=UTC_TIMESTAMP(3) WHERE id=? AND paused_reason IS NULL",
                reason, id);
    }

    Campaign pause(long operator, long id, String reason, String trace) {
        String why = reason == null || !reason.matches("[A-Z_]{1,40}") ? "MANUAL" : reason;
        return tx.execute(status -> {
            Campaign c = lock(id);
            if (c.warmedAt() == null) throw new ResponseStatusException(CONFLICT, "活动尚未预热");
            redis.pause(id, why);
            db.update("UPDATE campaign SET paused_reason=?,updated_at=UTC_TIMESTAMP(3) WHERE id=?", why, id);
            event(id, "PAUSED", operator, why, trace);
            return find(id).orElseThrow();
        });
    }

    /** Counts used by diagnostics and recovery. */
    record Ledger(long vouchers, long holders, long succeeded, long failed, long reconciling,
                  long compensationPending, long compensationVerify, long compensationDone) {}

    Ledger ledger(long id) {
        return db.queryForObject("""
            SELECT (SELECT COUNT(*) FROM voucher WHERE campaign_id=?) AS vouchers,
                   (SELECT COUNT(DISTINCT user_id) FROM voucher WHERE campaign_id=?) AS holders,
                   (SELECT COUNT(*) FROM claim_request WHERE campaign_id=? AND state='SUCCEEDED') AS ok,
                   (SELECT COUNT(*) FROM claim_request WHERE campaign_id=? AND state='FAILED') AS failed,
                   (SELECT COUNT(*) FROM claim_request WHERE campaign_id=? AND state IN ('RECONCILING','PROCESSING')) AS open,
                   (SELECT COUNT(*) FROM claim_compensation WHERE campaign_id=? AND state='PENDING') AS cp,
                   (SELECT COUNT(*) FROM claim_compensation WHERE campaign_id=? AND state='VERIFY') AS cv,
                   (SELECT COUNT(*) FROM claim_compensation WHERE campaign_id=? AND state='DONE') AS cd
            """, (rs, n) -> new Ledger(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5),
                rs.getLong(6), rs.getLong(7), rs.getLong(8)), id, id, id, id, id, id, id, id);
    }

    Map<String, Object> diagnostics(long id) {
        Campaign c = find(id).orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "活动不存在"));
        Ledger l = ledger(id);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("campaign", c);
        view.put("mysql", l);
        Map<String, Object> cache = redis.inspect(id);
        view.put("redis", cache);
        view.put("queueBacklog", queue.backlog());
        List<String> problems = new ArrayList<>();
        if (c.warmedAt() != null) {
            if (!"hash".equals(cache.get("metaType"))) problems.add("META_MISSING");
            if (!"string".equals(cache.get("stockType"))) problems.add("STOCK_MISSING");
            if (!"stream".equals(cache.get("streamType")) && !"none".equals(cache.get("streamType")))
                problems.add("STREAM_TYPE");
        }
        if (l.vouchers() != c.total() - c.remaining()) problems.add("MYSQL_STOCK_MISMATCH");
        if (l.vouchers() != l.holders()) problems.add("DUPLICATE_HOLDER");
        if (l.compensationVerify() > 0) problems.add("COMPENSATION_NEEDS_REVIEW");
        view.put("problems", problems);
        view.put("recovery", List.of(
                "1. 暂停受理：POST /internal/marketing/campaigns/" + id + "/pause",
                "2. 查看对账与恢复前检查：GET /internal/marketing/campaigns/" + id + "/preflight?op=rebuild"
                        + "（Stream 未读与 pending、RabbitMQ ready 与 unacked、消费中事务、未决补偿均为 0）",
                "3. 安全恢复：POST /internal/marketing/campaigns/" + id + "/rebuild（按 MySQL 已发券重建余量与持有人，"
                        + "恢复纪元 +1，迟到旧消息只会进入人工核验）",
                "4. 对账通过后恢复受理：POST /internal/marketing/campaigns/" + id + "/resume（会再次执行恢复前检查）"));
        return view;
    }

    /** Pauses a campaign whose keys disappeared while admitting. Called from the claim path. */
    void keysMissing(long id) {
        try {
            if (db.update("""
                UPDATE campaign SET paused_reason='REDIS_KEYS_MISSING',updated_at=UTC_TIMESTAMP(3)
                WHERE id=? AND warmed_at IS NOT NULL AND paused_reason IS NULL
                """, id) == 1) log.error("Campaign {} paused: Redis keys missing. Run diagnostics.", id);
        } catch (DataAccessException ex) {
            log.error("Could not record pause for campaign {}", id, ex);
        }
    }

    /** Time-driven transitions and key integrity for warmed campaigns. Idempotent across instances. */
    @Scheduled(fixedDelayString = "${starhub.marketing.lifecycle.ms:1000}")
    void lifecycle() {
        if (!lifecycle) return;
        try {
            db.update("""
                UPDATE campaign SET state='LIVE',updated_at=UTC_TIMESTAMP(3)
                WHERE state='READY' AND start_at<=UTC_TIMESTAMP(3) AND end_at>UTC_TIMESTAMP(3)
                """);
            db.update("""
                UPDATE campaign SET state='ENDED',updated_at=UTC_TIMESTAMP(3)
                WHERE state IN ('READY','LIVE') AND end_at<=UTC_TIMESTAMP(3)
                """);
            for (Campaign c : db.query(SELECT + """
                    WHERE c.state IN ('READY','LIVE') AND c.warmed_at IS NOT NULL AND c.paused_reason IS NULL
                    """, Campaigns::map)) {
                if (!"hash".equals(redis.type(Reservations.key(c.id(), "meta"))) || redis.stock(c.id()) == null) {
                    redis.pause(c.id(), "REDIS_KEYS_MISSING");
                    keysMissing(c.id());
                }
            }
        } catch (RuntimeException ex) {
            log.warn("Campaign lifecycle scan failed: {}", ex.toString());
        }
    }
}
