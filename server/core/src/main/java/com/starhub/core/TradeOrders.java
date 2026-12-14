package com.starhub.core;

import java.time.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.springframework.http.HttpStatus.*;

@Service
public class TradeOrders {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final PublishingMapper listings;
    private final OutboxWriter events;

    private final NoticeCenter notices;

    public TradeOrders(JdbcTemplate db, ObjectMapper json, PublishingMapper listings, OutboxWriter events,
                       NoticeCenter notices) {
        this.notices = notices;
        this.db = db;
        this.json = json;
        this.listings = listings;
        this.events = events;
    }

    public record Reserve(long listingId, int expectedVersion) {}
    public record Action(String reason) {}
    public record Snapshot(String title, String description, List<Listing.Image> images) {}
    public record Order(String id, String listingId, String buyerId, String sellerId,
                        String title, String description, List<Listing.Image> images,
                        long priceCent, String state, Instant expiresAt, Instant createdAt, Instant updatedAt) {}
    record Receipt(String digest, String result) {}
    record Change(String state, String listingState) {}

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(CONFLICT,"商品或订单状态已变化，请刷新后重试");
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(NOT_FOUND,"订单不存在或不可见");
    }

    private static void updated(int count) {
        if (count != 1) throw conflict();
    }

    private static Instant time(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column,LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private Order map(ResultSet rs, int row) throws SQLException {
        var s = json.readValue(rs.getString("snapshot"), Snapshot.class);
        return new Order(rs.getString("id"), rs.getString("listing_id"),rs.getString("buyer_id"),
            rs.getString("seller_id"),s.title(),s.description(),s.images(),rs.getLong("price_cent"),
            rs.getString("state"),time(rs,"expires_at"),time(rs,"created_at"),time(rs,"updated_at"));
    }

    public List<Order> mine(long user, String side) {
        String column = switch (side) {
            case "buyer" -> "buyer_id";
            case "seller" -> "seller_id";
            default -> throw new ResponseStatusException(BAD_REQUEST,"side 应为 buyer 或 seller");
        };
        return db.query("SELECT * FROM trade_order WHERE "+column+"=? ORDER BY updated_at DESC,id DESC",
                this::map,user);
    }

    public Order detail(long user,long id) {
        return db.query("SELECT * FROM trade_order WHERE id=? AND (buyer_id=? OR seller_id=?)",
                this::map,id,user,user).stream().findFirst().orElseThrow(TradeOrders::missing);
    }

    static String digest(String payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }

    private Order once(long user, String action, String key, String payload, Supplier<Order> command) {
        if (key==null || !key.matches("[!-~]{1,128}"))
            throw new ResponseStatusException(BAD_REQUEST,"请提供有效的 Idempotency-Key");
        String hash = digest(payload);
        // The unique row serializes concurrent retries. The row and response commit with the order.
        db.update("""
            INSERT INTO trade_request(user_id,action,request_key,digest,created_at)
            VALUES(?,?,?,?,UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE digest=digest
            """,user,action,key,hash);
        Receipt receipt = db.queryForObject("""
            SELECT digest,result FROM trade_request WHERE user_id=? AND action=? AND request_key=? FOR UPDATE
            """,(rs,n)->new Receipt(rs.getString(1),rs.getString(2)),user,action,key);
        if (!hash.equals(receipt.digest()))
            throw new ResponseStatusException(CONFLICT,"同一请求编号不能用于不同参数");
        if (receipt.result()!=null) return json.readValue(receipt.result(),Order.class);
        Order result = command.get();
        updated(db.update("UPDATE trade_request SET result=? WHERE user_id=? AND action=? AND request_key=?",
                json.writeValueAsString(result),user,action,key));
        return result;
    }

    @Transactional
    public Order reserve(long user, String key, Reserve form, String trace) {
        if (form.listingId()<=0 || form.expectedVersion()<=0)
            throw new ResponseStatusException(BAD_REQUEST,"请提供商品编号和版本");
        return once(user,"reserve",key,json.writeValueAsString(form),()->{
            long id = ThreadLocalRandom.current().nextLong(1_000_000,9_000_000_000_000_000L);
            updated(db.update("""
                UPDATE listing l JOIN app_user u ON u.id=? AND u.campus_id=l.campus_id
                SET l.status='RESERVED', l.active_order_id=?, l.version=l.version+1
                WHERE l.id=? AND l.seller_id<>u.id AND l.status='ON_SALE'
                  AND l.active_order_id IS NULL AND l.version=?
                """,user,id,form.listingId(),form.expectedVersion()));
            Listing item = listings.byId(form.listingId());
            Snapshot snapshot = new Snapshot(item.title(),item.description(),item.images());
            updated(db.update("""
                INSERT INTO trade_order(id,listing_id,buyer_id,seller_id,campus_id,snapshot,price_cent,state,
                                      request_id,expires_at,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,'RESERVED',?,UTC_TIMESTAMP(3)+INTERVAL 15 MINUTE,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """,id,form.listingId(),user,item.sellerId(),item.campusId(),json.writeValueAsString(snapshot),item.priceCent(),key));
            return record(id,user,null,"",trace,true);
        });
    }

    @Transactional
    public Order act(long user, long id, String action, String key, Action body, String trace) {
        String reason = body==null || body.reason()==null ? "" : body.reason().strip();
        if (reason.length()>200) throw new ResponseStatusException(BAD_REQUEST,"原因最多 200 字");
        return once(user,action,key,id+":"+reason,()->transition(id,user,action,reason,trace));
    }

    @Transactional
    public void timeout(long id) {
        transition(id,null,"timeout","",UUID.randomUUID().toString());
    }

    static Change decide(Order order, Long actor, String action, boolean due, boolean occupied) {
        boolean buyer = actor!=null && actor.toString().equals(order.buyerId());
        boolean seller = actor!=null && actor.toString().equals(order.sellerId());
        boolean reserved = "RESERVED".equals(order.state());
        boolean delivered = "HANDED_OVER".equals(order.state());
        if ("timeout".equals(action) && actor==null) {
            if (!due || !occupied) return null;
            if (reserved) return new Change("EXPIRED","ON_SALE");
            if (delivered) return new Change("MANUAL_REVIEW",null);
            return null;
        }
        if (!buyer && !seller) throw missing();
        if (("handover".equals(action) && !seller) || ("confirm".equals(action) && !buyer))
            throw new ResponseStatusException(FORBIDDEN,"当前身份不能执行此操作");
        if (!occupied || due) throw conflict();
        if ("cancel".equals(action) && reserved) return new Change("CANCELLED","ON_SALE");
        if ("handover".equals(action) && reserved) return new Change("HANDED_OVER",null);
        if ("confirm".equals(action) && delivered) return new Change("COMPLETED","SOLD");
        throw conflict();
    }

    private Order transition(long id, Long actor, String action, String reason, String trace) {
        // Only the immutable listing id is read before locks. Lock listing then order in every path.
        var refs = db.query("SELECT listing_id FROM trade_order WHERE id=?",(rs,n)->rs.getLong(1),id);
        if (refs.isEmpty()) throw missing();
        long listing = refs.getFirst();
        boolean occupied = Boolean.TRUE.equals(db.queryForObject("""
            SELECT status='RESERVED' AND active_order_id=? FROM listing WHERE id=? FOR UPDATE
            """,Boolean.class,id,listing));
        Order order = db.queryForObject("SELECT * FROM trade_order WHERE id=? FOR UPDATE",this::map,id);
        Instant now = db.queryForObject("SELECT UTC_TIMESTAMP(3)",LocalDateTime.class).toInstant(ZoneOffset.UTC);
        Change change = decide(order,actor,action,!now.isBefore(order.expiresAt()),occupied);
        if (change==null) return null;
        updated(db.update("""
            UPDATE trade_order SET state=?, updated_at=UTC_TIMESTAMP(3),
              expires_at=IF(?='HANDED_OVER',UTC_TIMESTAMP(3)+INTERVAL 24 HOUR,expires_at)
            WHERE id=? AND state=?
            """,change.state(),change.state(),id,order.state()));
        if (change.listingState()!=null) {
            updated(db.update("""
                UPDATE listing SET status=?,active_order_id=NULL,version=version+1
                WHERE id=? AND active_order_id=? AND status='RESERVED'
                """,change.listingState(),listing,id));
        }
        return record(id,actor,order.state(),reason,trace,change.listingState()!=null);
    }

    private Order record(long id, Long actor, String previous, String reason, String trace, boolean changed) {
        Order result = db.queryForObject("SELECT * FROM trade_order WHERE id=? FOR UPDATE",this::map,id);
        db.update("""
            INSERT INTO order_log(order_id,operator_id,from_state,to_state,reason,request_id,created_at)
            VALUES(?,?,?,?,?,?,UTC_TIMESTAMP(3))
            """,id,actor,previous,result.state(),reason,trace);
        events.order(result, trace);
        // V0.14: the notice commits with the state change (record() runs inside the order transaction).
        if (!result.state().equals(previous)) notices.order(result, actor);
        if (changed) events.listing(listings.byId(Long.parseLong(result.listingId())), trace);
        return result;
    }
}
