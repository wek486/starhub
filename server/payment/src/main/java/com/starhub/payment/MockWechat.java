package com.starhub.payment;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@Profile("mock & !prod & !production")
class MockWechat {
    private final JdbcTemplate db;
    private final byte[] key;

    MockWechat(JdbcTemplate db,@Value("${PAYMENT_KEY}") String secret) {
        this.db=db;
        if (secret.isBlank() || secret.length()<32) throw new IllegalArgumentException("Missing payment service key");
        key=secret.getBytes(StandardCharsets.UTF_8);
    }

    record Command(String orderId,long buyer,long total,String refundNo,long refund) {}
    record Result(String orderId,long total,long refunded) {}

    private void authenticate(String token) {
        if (!MessageDigest.isEqual(key,token.getBytes(StandardCharsets.UTF_8)))
            throw new ResponseStatusException(FORBIDDEN);
    }

    record Entry(boolean found,String orderId,String buyer,long total,long refunded,String paidAt,String refundedAt,String refundNo) {}

    @GetMapping("/internal/mock-wechat/{id}")
    @Transactional(readOnly=true)
    public Entry lookup(@RequestHeader("X-Payment-Key") String token,@PathVariable String id) {
        authenticate(token);
        if (!id.matches("[0-9a-f]{64}")) throw new ResponseStatusException(BAD_REQUEST);
        return db.query("""
            SELECT o.buyer,o.total,o.refunded,o.paid_at,r.refunded_at,r.request_no
            FROM payment_order o LEFT JOIN payment_refund r ON r.order_id=o.order_id
            WHERE o.order_id=? AND o.channel='MOCK_WECHAT'
            ORDER BY r.refunded_at DESC,r.request_no DESC LIMIT 1
            """,(r,n)->new Entry(true,id,r.getString(1),r.getLong(2),r.getLong(3),
                r.getObject(4,java.time.LocalDateTime.class).toString()+"Z",
                r.getString(5)==null?null:r.getObject(5,java.time.LocalDateTime.class).toString()+"Z",
                r.getString(6)),id).stream().findFirst().orElse(new Entry(false,id,null,0,0,null,null,null));
    }

    @PostMapping("/internal/mock-wechat")
    @Transactional
    public Result execute(@RequestHeader("X-Payment-Key") String token,@RequestBody Command c) {
        authenticate(token);
        if (c.orderId==null || !c.orderId.matches("[0-9a-f]{64}") || c.buyer<=0 || c.total<=0 ||
            (c.refundNo==null ? c.refund!=0 : !c.refundNo.matches("[A-Za-z0-9_-]{1,40}") || c.refund<=0))
            throw new ResponseStatusException(BAD_REQUEST);

        if (c.refundNo==null) {
            db.update("""
                INSERT INTO payment_order(order_id,buyer,channel,total,paid_at)
                VALUES(?,?,'MOCK_WECHAT',?,UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE order_id=order_id
                """,c.orderId,c.buyer,c.total);
        }
        long refunded=db.query("""
            SELECT refunded FROM payment_order WHERE order_id=? AND buyer=? AND total=?
            AND channel='MOCK_WECHAT' FOR UPDATE
            """,(r,n)->r.getLong(1),c.orderId,c.buyer,c.total).stream().findFirst()
            .orElseThrow(()->new ResponseStatusException(CONFLICT));
        if (c.refundNo!=null) {
            var existing=db.queryForList("SELECT amount FROM payment_refund WHERE order_id=? AND request_no=?",
                Long.class,c.orderId,c.refundNo);
            if (!existing.isEmpty()) {
                if (existing.getFirst()!=c.refund) throw new ResponseStatusException(CONFLICT);
            } else {
                if (c.refund>c.total-refunded) throw new ResponseStatusException(CONFLICT);
                db.update("INSERT INTO payment_refund(order_id,request_no,amount,refunded_at) VALUES(?,?,?,UTC_TIMESTAMP(3))",
                    c.orderId,c.refundNo,c.refund);
                refunded+=c.refund;
                db.update("UPDATE payment_order SET refunded=? WHERE order_id=?",refunded,c.orderId);
            }
        }
        return new Result(c.orderId,c.total,refunded);
    }
}
