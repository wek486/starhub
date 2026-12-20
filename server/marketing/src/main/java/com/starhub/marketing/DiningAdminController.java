package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/internal/marketing/dining-shops")
class DiningAdminController {
    private final JdbcTemplate db;

    DiningAdminController(JdbcTemplate db) { this.db=db; }

    record Rule(int minimum,int discount) {}

    @GetMapping("/offers/{campaign}")
    ApiResponse<Rule> rule(@PathVariable long campaign,@RequestAttribute String requestId) {
        return ApiResponse.ok(db.query("SELECT minimum_cents,discount_cents FROM dining_offer WHERE campaign_id=?",
                (r,n)->new Rule(r.getInt(1),r.getInt(2)),campaign).stream().findFirst().orElse(new Rule(0,0)),requestId);
    }

    @PostMapping("/offers/{campaign}")
    ApiResponse<Boolean> configure(@PathVariable long campaign,@RequestBody Rule rule,@RequestAttribute String requestId) {
        if (rule.minimum<rule.discount || rule.discount<0 || rule.minimum>10000000)
            throw new ResponseStatusException(BAD_REQUEST,"减免金额不能大于门槛");
        if (db.queryForObject("SELECT COUNT(*) FROM campaign WHERE id=?",Integer.class,campaign)==0)
            throw new ResponseStatusException(NOT_FOUND,"活动不存在");
        db.update("""
            INSERT INTO dining_offer(campaign_id,minimum_cents,discount_cents) VALUES(?,?,?)
            ON DUPLICATE KEY UPDATE minimum_cents=?,discount_cents=?
            """,campaign,rule.minimum,rule.discount,rule.minimum,rule.discount);
        return ApiResponse.ok(true,requestId);
    }

    record Store(String id,String name,String campus,String applicant,String state,boolean enabled,long products,
                 Double lng,Double lat,String address) {}

    @GetMapping
    ApiResponse<List<Store>> shops(@RequestAttribute String requestId) {
        return ApiResponse.ok(db.query("""
            SELECT s.id,s.name,s.campus_id,a.username,s.state,x.enabled,
                   (SELECT COUNT(*) FROM dining_item i WHERE i.shop_id=s.id AND i.listed=TRUE),
                   x.longitude,x.latitude,a.address
            FROM shop s LEFT JOIN dining_store x ON x.shop_id=s.id
            LEFT JOIN merchant_application a ON a.shop_id=s.id AND a.state='APPROVED'
            ORDER BY s.campus_id,s.id
            """,(r,n)->new Store(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getBoolean(6),r.getLong(7),r.getObject(8,Double.class),
                r.getObject(9,Double.class),r.getString(10))),requestId);
    }

    record Point(Double lng,Double lat) {}
    @PostMapping("/{id}/location")
    ApiResponse<Boolean> location(@PathVariable long id,@RequestBody Point p,
                                 @RequestAttribute(MarketingGuard.OPERATOR) Long operator,
                                 @RequestAttribute String requestId) {
        if (p.lng==null || p.lat==null || !(p.lng>=73 && p.lng<=136 && p.lat>=3 && p.lat<=54))
            throw new ResponseStatusException(BAD_REQUEST,"请检查门店经纬度");
        if (db.queryForObject("SELECT COUNT(*) FROM shop WHERE id=?",Integer.class,id)==0)
            throw new ResponseStatusException(NOT_FOUND,"门店不存在");
        db.update("""
            INSERT INTO dining_store(shop_id,enabled,longitude,latitude,operator_id,updated_at)
            VALUES(?,FALSE,?,?,?,UTC_TIMESTAMP(3))
            ON DUPLICATE KEY UPDATE longitude=?,latitude=?,operator_id=?,updated_at=UTC_TIMESTAMP(3)
            """,id,p.lng,p.lat,operator,p.lng,p.lat,operator);
        return ApiResponse.ok(true,requestId);
    }

    @PostMapping("/{id}/{enabled}")
    ApiResponse<Boolean> change(@PathVariable long id, @PathVariable boolean enabled,
                                @RequestAttribute(MarketingGuard.OPERATOR) Long operator,
                                @RequestAttribute String requestId) {
        if (db.queryForObject("SELECT COUNT(*) FROM shop WHERE id=? AND state='ACTIVE'",Integer.class,id)==0)
            throw new ResponseStatusException(NOT_FOUND,"找不到营业中的门店");
        db.update("""
            INSERT INTO dining_store(shop_id,enabled,operator_id,updated_at) VALUES(?,?,?,UTC_TIMESTAMP(3))
            ON DUPLICATE KEY UPDATE enabled=?,operator_id=?,updated_at=UTC_TIMESTAMP(3)
            """,id,enabled,operator,enabled,operator);
        return ApiResponse.ok(true,requestId);
    }
}
