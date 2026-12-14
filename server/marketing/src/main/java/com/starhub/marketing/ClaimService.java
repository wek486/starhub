package com.starhub.marketing;

import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/** Student-facing reads and the claim command. */
@Service
public class ClaimService {
    /** Unfinished results older than this are shown as RECONCILING (being verified). */
    static final long RECONCILE_AFTER_MS = 300_000;
    private final JdbcTemplate db;
    private final Campaigns campaigns;
    private final Reservations redis;
    private final ClaimQueue queue;

    ClaimService(JdbcTemplate db, Campaigns campaigns, Reservations redis, ClaimQueue queue) {
        this.db = db;
        this.campaigns = campaigns;
        this.redis = redis;
        this.queue = queue;
    }

    /**
     * V0.8: {@code code} is always masked (AB••••••••YZ); the usable code is only returned by
     * {@link #code(long, long)} to its owner while the voucher can still be redeemed. status is what the
     * student sees: AVAILABLE (可用), REDEEMED (已核销) or EXPIRED (已过期); state is the stored state.
     */
    public record Voucher(String id, String campaignId, String title, String shopId, String shopName, String timezone,
                          String code, String status, String state, Instant expiresAt, Instant createdAt,
                          Instant redeemedAt) {}

    /** The usable code, shown full screen to the staff member. */
    public record VoucherCode(String id, String code, String shopName, String timezone, Instant expiresAt) {}

    static String mask(String code) {
        if (code == null || code.length() < 6) return "••••";
        return code.substring(0, 2) + "••••••••" + code.substring(code.length() - 2);
    }

    static String status(String state, Instant expiresAt, Instant now) {
        if ("REDEEMED".equals(state)) return "REDEEMED";
        if (expiresAt != null && !expiresAt.isAfter(now)) return "EXPIRED";
        return "AVAILABLE";
    }

    private static final String VOUCHER_COLUMNS = """
        v.id,v.campaign_id,c.title,c.shop_id,s.name AS shop_name,s.timezone,v.code,v.state,v.expires_at,v.created_at,
        v.redeemed_at
        """;

    private static Voucher voucher(java.sql.ResultSet rs, Instant now) throws java.sql.SQLException {
        Instant expires = Campaigns.utc(rs, "expires_at");
        String state = rs.getString("state");
        return new Voucher(rs.getString("id"), rs.getString("campaign_id"), rs.getString("title"), rs.getString("shop_id"),
                rs.getString("shop_name"), rs.getString("timezone"), mask(rs.getString("code")), status(state, expires, now),
                state, expires, Campaigns.utc(rs, "created_at"), Campaigns.utc(rs, "redeemed_at"));
    }

    public record Claim(String requestId, String campaignId, String state, String reason, Instant acceptedAt,
                        Voucher voucher) {}

    /** Mine: NONE, PROCESSING, SUCCEEDED, FAILED or RECONCILING. */
    public record View(String id, String title, String description, String shopName, long campusId, String timezone,
                       Instant startAt, Instant endAt, Instant voucherExpiresAt, int total, long remaining,
                       String remainingSource, String phase, boolean paused, Claim mine) {}

    /** HTTP status plus the body data; reason is set for every refusal. */
    public record Answer(HttpStatus status, String message, Claim claim, String reason) {}

    static String phase(Campaigns.Campaign c, Instant now, long remaining, boolean paused) {
        if (now.isBefore(c.startAt())) return "UPCOMING";
        if (!now.isBefore(c.endAt()) || "ENDED".equals(c.state())) return "ENDED";
        if (remaining <= 0) return "SOLD_OUT";
        if (paused) return "PAUSED";
        return "LIVE";
    }

    View view(Campaigns.Campaign c, long user, Instant now) {
        Long cached = null;
        String paused = null;
        try {
            cached = redis.stock(c.id());
            paused = redis.paused(c.id());
        } catch (RuntimeException redisDown) {
            // Display falls back to MySQL; admission reports its own error.
        }
        long remaining = cached != null ? Math.max(0, cached) : c.remaining();
        boolean stopped = c.pausedReason() != null || (paused != null && !"0".equals(paused));
        return new View(Long.toString(c.id()), c.title(), c.description(), c.shopName(), c.campusId(), c.timezone(),
                c.startAt(), c.endAt(), c.voucherExpiresAt(), c.total(), remaining, cached != null ? "redis" : "mysql",
                phase(c, now, remaining, stopped), stopped, mine(c.id(), user));
    }

    List<View> list(long user, long campus) {
        Instant now = campaigns.now();
        return campaigns.visible(campus).stream().map(c -> view(c, user, now)).toList();
    }

    View detail(long user, long campus, long id) {
        var c = campaigns.find(id).filter(x -> x.campusId() == campus && !"DRAFT".equals(x.state()))
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "活动不存在或不属于当前校区"));
        return view(c, user, campaigns.now());
    }

    /** The user's claim on a campaign: persisted voucher first, then the Redis reservation. */
    Claim mine(long campaign, long user) {
        var held = db.query("SELECT request_id FROM voucher WHERE campaign_id=? AND user_id=?",
                (rs, n) -> rs.getString(1), campaign, user);
        if (!held.isEmpty()) return status(user, held.getFirst());
        String request;
        try {
            request = redis.holder(campaign, user);
        } catch (RuntimeException redisDown) {
            request = null;
        }
        if (request == null) {
            var last = db.query("""
                SELECT request_id FROM claim_request WHERE user_id=? AND campaign_id=? ORDER BY id DESC LIMIT 1
                """, (rs, n) -> rs.getString(1), user, campaign);
            if (last.isEmpty()) return null;
            request = last.getFirst();
        }
        try {
            return status(user, request);
        } catch (ResponseStatusException gone) {
            return null;
        }
    }

    /** Only the owner can see a result. Persisted rows win over the Redis reservation. */
    Claim status(long user, String requestId) {
        long campaign;
        try {
            campaign = Reservations.campaignOf(requestId);
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(NOT_FOUND, "领取记录不存在");
        }
        Instant now = Instant.now();
        var rows = db.query("""
            SELECT r.user_id,r.state AS rstate,r.reason,r.accepted_at,v.id AS vid,v.code,v.state AS vstate,v.expires_at,
                   v.created_at AS vcreated,v.redeemed_at,c.title,c.shop_id,s.name AS shop_name,s.timezone
            FROM claim_request r JOIN campaign c ON c.id=r.campaign_id JOIN shop s ON s.id=c.shop_id
            LEFT JOIN voucher v ON v.request_id=r.request_id
            WHERE r.request_id=?
            """, (rs, n) -> {
                if (rs.getLong("user_id") != user) return null;
                Voucher v = null;
                if (rs.getObject("vid") != null) {
                    Instant expires = Campaigns.utc(rs, "expires_at");
                    String vstate = rs.getString("vstate");
                    v = new Voucher(rs.getString("vid"), Long.toString(campaign), rs.getString("title"),
                            rs.getString("shop_id"), rs.getString("shop_name"), rs.getString("timezone"),
                            mask(rs.getString("code")), status(vstate, expires, now), vstate, expires,
                            Campaigns.utc(rs, "vcreated"), Campaigns.utc(rs, "redeemed_at"));
                }
                return new Claim(requestId, Long.toString(campaign), rs.getString("rstate"), rs.getString("reason"),
                        Campaigns.utc(rs, "accepted_at"), v);
            }, requestId);
        if (!rows.isEmpty()) {
            if (rows.getFirst() == null) throw new ResponseStatusException(NOT_FOUND, "领取记录不存在");
            return rows.getFirst();
        }
        Reservations.Pending pending;
        try {
            pending = redis.pending(requestId);
        } catch (RuntimeException redisDown) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "结果暂时无法查询，请稍后重试");
        }
        if (pending == null || pending.userId() != user) throw new ResponseStatusException(NOT_FOUND, "领取记录不存在");
        String state = pending.state();
        String reason = null;
        if ("PROCESSING".equals(state) && System.currentTimeMillis() - pending.acceptedAt() > RECONCILE_AFTER_MS)
            state = "RECONCILING";
        if ("FAILED".equals(state)) reason = "RETURNED";
        // V0.8: marked by a safe rebuild: the request never reached MySQL and its place was not kept.
        if ("LOST".equals(state)) {
            state = "FAILED";
            reason = "LOST_RETRY";
        }
        return new Claim(requestId, Long.toString(campaign), state, reason,
                pending.acceptedAt() > 0 ? Instant.ofEpochMilli(pending.acceptedAt()) : null, null);
    }

    List<Voucher> vouchers(long user) {
        Instant now = campaigns.now();
        return db.query("SELECT " + VOUCHER_COLUMNS + """
            FROM voucher v JOIN campaign c ON c.id=v.campaign_id JOIN shop s ON s.id=c.shop_id
            WHERE v.user_id=? ORDER BY v.id DESC LIMIT 100
            """, (rs, n) -> voucher(rs, now), user);
    }

    /**
     * Owner-only reveal of a usable code. Another user's voucher answers 404 (no existence leak);
     * a redeemed or expired voucher answers 409, because its code must not circulate any more.
     */
    VoucherCode code(long user, long voucherId) {
        Instant now = campaigns.now();
        record Row(Voucher voucher, String code) {}
        var rows = db.query("SELECT " + VOUCHER_COLUMNS + """
            ,v.user_id AS owner FROM voucher v JOIN campaign c ON c.id=v.campaign_id JOIN shop s ON s.id=c.shop_id
            WHERE v.id=?
            """, (rs, n) -> rs.getLong("owner") == user ? new Row(voucher(rs, now), rs.getString("code")) : null, voucherId);
        if (rows.isEmpty() || rows.getFirst() == null) throw new ResponseStatusException(NOT_FOUND, "券不存在");
        Row row = rows.getFirst();
        Voucher v = row.voucher();
        if (!"AVAILABLE".equals(v.status()))
            throw new ResponseStatusException(CONFLICT, "REDEEMED".equals(v.status()) ? "该券已核销" : "该券已过期");
        return new VoucherCode(v.id(), row.code(), v.shopName(), v.timezone(), v.expiresAt());
    }

    private static Answer refuse(HttpStatus status, String reason, String message) {
        return new Answer(status, message, null, reason);
    }

    private static boolean terminal(String state) {
        return "SUCCEEDED".equals(state) || "FAILED".equals(state);
    }

    /**
     * Idempotency scope: (user, Idempotency-Key). The same key retried for the same campaign returns
     * the original request; the same key for another campaign is refused with 409. A different key
     * by a user who already holds a reservation is refused with ALREADY_CLAIMED and the original id.
     */
    Answer claim(long user, long campus, long campaign, String key, String trace) {
        if (key == null || !key.matches("[!-~]{8,128}"))
            return refuse(BAD_REQUEST, "INVALID_KEY", "请提供 8～128 位可见字符的 Idempotency-Key");
        if (!queue.enabled()) return refuse(SERVICE_UNAVAILABLE, "UNAVAILABLE", "领取服务未启用，请稍后再试");
        Reservations.Admission a;
        try {
            if (!redis.bindKey(user, key, campaign))
                return refuse(CONFLICT, "KEY_REUSED", "同一请求编号不能用于不同活动");
            a = redis.claim(campaign, user, campus, key, Reservations.newRequestId(campaign), trace);
        } catch (RuntimeException redisDown) {
            return refuse(SERVICE_UNAVAILABLE, "UNAVAILABLE", "领取服务暂时不可用，请稍后重试");
        }
        return switch (a.outcome()) {
            case ACCEPTED -> new Answer(ACCEPTED, "已受理，正在发券", new Claim(a.requestId(), Long.toString(campaign),
                    "PROCESSING", null, Instant.ofEpochMilli(Long.parseLong(a.detail())), null), null);
            case EXISTING -> {
                Claim c = status(user, a.requestId());
                yield new Answer(terminal(c.state()) ? OK : ACCEPTED, "同一请求的原结果", c, null);
            }
            case DUPLICATE -> new Answer(CONFLICT, "你已领取过该活动", status(user, a.requestId()), "ALREADY_CLAIMED");
            case NOT_STARTED -> refuse(CONFLICT, "NOT_STARTED", "活动尚未开始");
            case ENDED -> refuse(CONFLICT, "ENDED", "活动已结束");
            case SOLD_OUT -> refuse(CONFLICT, "SOLD_OUT", "券已抢完");
            case FORBIDDEN -> refuse(NOT_FOUND, "NOT_FOUND", "活动不存在或不属于当前校区");
            case INVALID -> refuse(BAD_REQUEST, "INVALID", "请求参数无效");
            case UNAVAILABLE -> unavailable(campaign, campus, a.detail());
        };
    }

    private Answer unavailable(long campaign, long campus, String detail) {
        if ("META_MISSING".equals(detail)) {
            var c = campaigns.find(campaign).orElse(null);
            if (c == null || c.campusId() != campus || c.warmedAt() == null)
                return refuse(NOT_FOUND, "NOT_FOUND", "活动不存在或不属于当前校区");
            if ("ENDED".equals(c.state())) return refuse(CONFLICT, "ENDED", "活动已结束");
            campaigns.keysMissing(campaign);
        } else if ("STOCK_MISSING".equals(detail) || "BAD_KEY_TYPE".equals(detail)) {
            campaigns.keysMissing(campaign);
        }
        return refuse(SERVICE_UNAVAILABLE, "UNAVAILABLE", "活动暂停受理，请稍后再试");
    }
}
