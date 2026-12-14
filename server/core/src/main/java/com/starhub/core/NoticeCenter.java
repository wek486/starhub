package com.starhub.core;

import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.BAD_REQUEST;

/**
 * V0.14 notification center. One table (user_notice) that every Core feature writes to inside its own
 * transaction, so a notice exists exactly when the change it describes committed. The dedupe key makes
 * replays (a retried request, a job that runs twice) produce one notice per user.
 */
@Service
public class NoticeCenter {
    static final List<String> KINDS = List.of("ORDER", "ERRAND", "COMMUNITY", "SECURITY");
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(NoticeCenter.class);
    private final JdbcTemplate db;

    public NoticeCenter(JdbcTemplate db) { this.db = db; }

    public record Item(String id, String kind, String title, String body, String link, boolean read, Instant createdAt) {}
    public record Page(Unread unread, List<Item> items, String nextBefore) {}
    public record Unread(int total, Map<String, Integer> byKind) {}
    public record Read(String upTo, String kind, String id) {}

    static String cut(String value, int max) {
        String v = value == null ? "" : value.strip().replaceAll("\\s+", " ");
        return v.codePointCount(0, v.length()) <= max ? v : v.substring(0, v.offsetByCodePoints(0, max - 1)) + "…";
    }

    /** Adds one notice. A repeated dedupe key for the same user is ignored; null means "always new". */
    public void add(long user, String kind, String title, String body, String link, String dedupe) {
        if (!KINDS.contains(kind)) throw new IllegalArgumentException(kind);
        db.update("""
            INSERT INTO user_notice(user_id,kind,title,body,link,dedupe,created_at)
            VALUES(?,?,?,?,?,?,UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE id=id
            """, user, kind, cut(title, 60), cut(body, 200), link == null ? "" : link,
                dedupe == null ? "u:" + UUID.randomUUID() : dedupe);
    }

    static String kind(String value) {
        if (value == null || value.isBlank() || "ALL".equals(value)) return null;
        if (!KINDS.contains(value)) throw new ResponseStatusException(BAD_REQUEST, "kind 应为 ALL、ORDER、ERRAND、COMMUNITY 或 SECURITY");
        return value;
    }

    static long id(String value, String name) {
        if (value == null || !value.matches("[1-9][0-9]{0,17}")) throw new ResponseStatusException(BAD_REQUEST, name + " 无效");
        return Long.parseLong(value);
    }

    public Unread unread(long user) {
        Map<String, Integer> byKind = new LinkedHashMap<>();
        KINDS.forEach(k -> byKind.put(k, 0));
        int[] total = {0};
        db.query("SELECT kind,COUNT(*) FROM user_notice WHERE user_id=? AND read_at IS NULL GROUP BY kind", rs -> {
            byKind.put(rs.getString(1), rs.getInt(2));
            total[0] += rs.getInt(2);
        }, user);
        return new Unread(total[0], byKind);
    }

    public Page page(long user, String kindParam, String before, Integer limitParam) {
        String kind = kind(kindParam);
        int limit = limitParam == null ? 20 : limitParam;
        if (limit < 1 || limit > 50) throw new ResponseStatusException(BAD_REQUEST, "limit 应在 1～50 之间");
        long cursor = before == null || before.isBlank() ? Long.MAX_VALUE : id(before, "before");
        List<Object> args = new ArrayList<>(List.of(user, cursor));
        if (kind != null) args.add(kind);
        args.add(limit + 1);
        List<Item> rows = db.query("""
            SELECT id,kind,title,body,link,read_at IS NOT NULL,created_at FROM user_notice
            WHERE user_id=? AND id<?""" + (kind == null ? "" : " AND kind=?") + " ORDER BY id DESC LIMIT ?",
            (rs, n) -> new Item(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                    rs.getBoolean(6), rs.getObject(7, LocalDateTime.class).toInstant(ZoneOffset.UTC)), args.toArray());
        String next = rows.size() > limit ? rows.get(limit - 1).id() : null;
        return new Page(unread(user), rows.size() > limit ? rows.subList(0, limit) : rows, next);
    }

    /** Marks one notice, or this user's notices up to an id (optionally of one kind), as read. Idempotent. */
    public Unread read(long user, Read form) {
        if (form != null && form.id() != null) {
            db.update("UPDATE user_notice SET read_at=UTC_TIMESTAMP(3) WHERE user_id=? AND id=? AND read_at IS NULL",
                    user, id(form.id(), "id"));
            return unread(user);
        }
        long upTo = id(form == null ? null : form.upTo(), "upTo");
        String kind = kind(form.kind());
        if (kind == null)
            db.update("UPDATE user_notice SET read_at=UTC_TIMESTAMP(3) WHERE user_id=? AND id<=? AND read_at IS NULL", user, upTo);
        else
            db.update("UPDATE user_notice SET read_at=UTC_TIMESTAMP(3) WHERE user_id=? AND id<=? AND kind=? AND read_at IS NULL",
                    user, upTo, kind);
        return unread(user);
    }

    // ---- wording for the features that write notices ---------------------------------------------

    /** Trade orders: the other party learns about each state change; system changes reach both. */
    void order(TradeOrders.Order o, Long actor) {
        long buyer = Long.parseLong(o.buyerId()), seller = Long.parseLong(o.sellerId());
        String t = "「" + cut(o.title(), 20) + "」", key = "order:" + o.id() + ":" + o.state();
        String toBuyer = "order:buyer:" + o.id(), toSeller = "order:seller:" + o.id();
        switch (o.state()) {
            case "RESERVED" -> add(seller, "ORDER", "商品被预约", t + "有同学预约了，请在消息里约好面交", toSeller, key);
            case "CANCELLED" -> {
                if (actor == null || actor != buyer) add(buyer, "ORDER", "预约已取消", t + "的预约已取消", toBuyer, key);
                if (actor == null || actor != seller) add(seller, "ORDER", "预约已取消", t + "的预约已取消，商品重新上架", toSeller, key);
            }
            case "EXPIRED" -> {
                add(buyer, "ORDER", "预约已过期", t + "超时未交接，预约已释放", toBuyer, key);
                add(seller, "ORDER", "预约已过期", t + "超时未交接，商品重新上架", toSeller, key);
            }
            case "HANDED_OVER" -> add(buyer, "ORDER", "卖家已确认交接", "收到" + t + "后请确认完成", toBuyer, key);
            case "COMPLETED" -> {
                add(seller, "ORDER", "交易完成", t + "买家已确认收货", toSeller, key);
                if (actor == null) add(buyer, "ORDER", "交易完成", t + "已自动确认完成", toBuyer, key);
            }
            case "MANUAL_REVIEW" -> {
                add(buyer, "ORDER", "订单转人工处理", t + "超时未确认，平台将人工核实", toBuyer, key);
                add(seller, "ORDER", "订单转人工处理", t + "超时未确认，平台将人工核实", toSeller, key);
            }
            default -> {}
        }
    }

    /** New sign-in on the account. Best effort: a sign-in never fails because of its notice. */
    void signIn(long user, String sid, String device, boolean scanned) {
        try {
            add(user, "SECURITY", scanned ? "扫码登录了新设备" : "账号在新设备登录",
                    cut(device, 40) + (scanned ? " 已通过手机确认登录。" : " 已登录。") + "如果不是你本人，请在“登录设备”里移除它。",
                    "devices", "login:" + sid);
        } catch (org.springframework.dao.DataAccessException failed) {
            log.warn("sign-in notice not written: {}", failed.getClass().getSimpleName());
        }
    }
}
