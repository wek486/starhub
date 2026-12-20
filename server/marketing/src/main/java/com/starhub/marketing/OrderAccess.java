package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import com.starhub.common.HandoffCodes;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@ConditionalOnProperty(name="starhub.dining.enabled",havingValue="true")
class OrderAccess {
    private final String key;
    private final CoreClient core;
    private final JdbcTemplate db;
    private final StringRedisTemplate redis;

    OrderAccess(@Value("${STARHUB_INTERNAL_KEY}") String key, CoreClient core, JdbcTemplate db, StringRedisTemplate redis) {
        this.key=key;
        this.core=core;
        this.db=db;
        this.redis=redis;
    }

    record Order(String id,long campus,long buyer,String state,Long errand,boolean staff) {}
    record Access(String room,String role) {}
    record Rating(int stars,String comment) {}
    record Summary(int count,double average,List<Rating> reviews) {}

    private static ResponseStatusException denied() {
        return new ResponseStatusException(FORBIDDEN,"当前订单不可操作或会话已结束");
    }

    private Order find(long user,String ref,boolean delivery) {
        if (ref==null || !ref.matches(delivery?"[1-9][0-9]{0,17}":"[a-f0-9]{64}")) throw denied();
        return db.query("""
            SELECT d.id,d.campus_id,d.buyer,d.state,x.errand_id,
                EXISTS (SELECT 1 FROM shop_member m WHERE m.user_id=? AND m.shop_id=d.shop_id AND m.state='ACTIVE')
            FROM dining_order d JOIN shop s ON s.id=d.shop_id LEFT JOIN dining_delivery x ON x.order_id=d.id
            WHERE s.state='ACTIVE' AND
            """+(delivery?" x.errand_id=?":" d.id=?"),
            (r,n)->new Order(r.getString(1),r.getLong(2),r.getLong(3),r.getString(4),r.getObject(5,Long.class),r.getBoolean(6)),
            user,ref).stream().findFirst().orElseThrow(OrderAccess::denied);
    }

    private CoreClient.Status live(Order o) {
        if (o.errand==null || !"DISPATCHING".equals(o.state)) throw denied();
        return core.status(key,List.of(o.errand)).data().stream().filter(s->s.id().equals(o.errand.toString()))
                .findFirst().orElseThrow(OrderAccess::denied);
    }

    // IM forwards its authenticated account. Never trust client-provided membership or a cached epoch.
    @GetMapping("/internal/marketing/order-chat/{ref}")
    ApiResponse<Access> access(@RequestAttribute(MarketingGuard.OPERATOR) Long user,@PathVariable String ref,
                               @RequestAttribute String requestId) {
        boolean delivery=ref.length()!=64;
        Order o=find(user,ref,delivery);
        String role=o.buyer==user?"BUYER":o.staff?"SHOP":null;
        String room="order:"+o.id;
        if (delivery) {
            var status=live(o);
            if (!Set.of("ACCEPTED","PICKED_UP","DELIVERED").contains(status.state())) throw denied();
            if (user.equals(status.runnerId())) role="RUNNER";
            room="delivery:"+o.errand+":"+status.epoch();
        } else if (Set.of("DONE","CANCELLED").contains(o.state)) throw denied();
        if (role==null) throw denied();
        return ApiResponse.ok(new Access(room,role),requestId);
    }

    String pickupCode(Dining.Actor actor,String id) {
        Order o=find(actor.user(),id,false);
        if (o.campus!=actor.campus()) throw denied();
        if ("READY".equals(o.state) && o.buyer==actor.user()) return HandoffCodes.issue(key,"self",o.id,0);
        if (!o.staff) throw denied();
        var status=live(o);
        if (!"ACCEPTED".equals(status.state()) || Objects.equals(actor.user(),status.runnerId())) throw denied();
        return HandoffCodes.issue(key,"pickup",status.id(),status.epoch());
    }

    void verify(String id,String code) {
        String attempts="starhub:handoff:self:"+id;
        long n=redis.opsForValue().increment(attempts);
        if (n==1) redis.expire(attempts,Duration.ofMinutes(1));
        if (n>6) throw new ResponseStatusException(TOO_MANY_REQUESTS,"请稍后重试");
        if (!HandoffCodes.matches(HandoffCodes.issue(key,"self",id,0),code))
            throw new ResponseStatusException(BAD_REQUEST,"取餐码不正确");
    }

    void rate(Dining.Actor actor,String id,Rating r) {
        if (r.stars<1 || r.stars>5 || r.comment==null || r.comment.length()>200)
            throw new ResponseStatusException(BAD_REQUEST,"请填写 1～5 星及 200 字以内的评价");
        if (db.update("""
            UPDATE dining_runner_review SET stars=?,comment_text=?,reviewed_at=UTC_TIMESTAMP(3)
            WHERE order_id=? AND stars IS NULL AND EXISTS
            (SELECT 1 FROM dining_order WHERE id=? AND buyer=? AND campus_id=? AND state='DONE')
            """,r.stars,r.comment.strip(),id,id,actor.user(),actor.campus())!=1)
            throw new ResponseStatusException(CONFLICT,"仅本人已完成的配送订单可评价一次");
    }

    Summary mine(long user) {
        var rows=db.query("""
            SELECT stars,comment_text FROM dining_runner_review WHERE runner_id=? AND stars IS NOT NULL
            ORDER BY reviewed_at DESC LIMIT 30
            """,(r,n)->new Rating(r.getInt(1),r.getString(2)),user);
        return db.queryForObject("SELECT COUNT(stars),AVG(stars) FROM dining_runner_review WHERE runner_id=?",
                (r,n)->new Summary(r.getInt(1),r.getDouble(2),rows),user);
    }
}
