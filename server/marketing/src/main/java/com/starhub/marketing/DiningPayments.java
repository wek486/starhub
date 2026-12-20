package com.starhub.marketing;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

/** dining_payment is a durable work queue. Never hold an order lock across an HTTP call. */
@Service
@Profile("local & !prod & !production")
@ConditionalOnProperty(name={"starhub.dining.enabled","starhub.payment.mock"},havingValue="true")
class DiningPayments {
    record Command(String orderId,long buyer,long total,String refundNo,long refund) {}
    record Result(String orderId,long total,long refunded) {}
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final RestClient client;
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(DiningPayments.class);

    DiningPayments(JdbcTemplate db,PlatformTransactionManager manager,@Value("${PAYMENT_KEY}") String key,
                   @Value("${starhub.payment.port:8150}") int port) {
        if (key.isBlank() || key.length()<32) throw new IllegalArgumentException("Missing payment service key");
        this.db=db;
        tx=new TransactionTemplate(manager);
        var factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(1));
        factory.setReadTimeout(Duration.ofSeconds(3));
        client=RestClient.builder().baseUrl("http://127.0.0.1:"+port).requestFactory(factory)
            .defaultHeader("X-Payment-Key",key).build();
    }

    record Entry(boolean found,String orderId,String buyer,long total,long refunded,String paidAt,String refundedAt,String refundNo) {}

    Entry lookup(String id) {
        var entry=client.get().uri("/internal/mock-wechat/{id}",id).retrieve().body(Entry.class);
        if (entry==null || !id.equals(entry.orderId)) throw new IllegalStateException("Unexpected payment response");
        return entry;
    }

    @Scheduled(fixedDelay=1500)
    void relay() {
        var jobs=db.query("""
            SELECT d.id,d.buyer,d.total,p.state,p.refund_cent FROM dining_payment p
            JOIN dining_order d ON d.id=p.order_id
            WHERE p.state IN ('PAYING','REFUNDING') AND p.retry_at<=UTC_TIMESTAMP(3)
            ORDER BY p.retry_at LIMIT 20
            """,(r,n)->{
                boolean refund="REFUNDING".equals(r.getString(4));
                return new Command(r.getString(1),r.getLong(2),r.getLong(3),
                    refund?"refund-1":null,refund?r.getLong(5):0);
            });
        for (var c:jobs) {
            if (db.update("""
                UPDATE dining_payment SET retry_at=TIMESTAMPADD(SECOND,10,UTC_TIMESTAMP(3))
                WHERE order_id=? AND state=? AND retry_at<=UTC_TIMESTAMP(3)
                """,c.orderId,c.refundNo==null?"PAYING":"REFUNDING")!=1) continue;
            try {
                var result=client.post().uri("/internal/mock-wechat").body(c).retrieve().body(Result.class);
                complete(c,result);
            } catch (RuntimeException ex) {
                db.update("""
                    INSERT INTO dining_payment_watch(order_id,failures,failed_at) VALUES(?,1,UTC_TIMESTAMP(3))
                    ON DUPLICATE KEY UPDATE failures=failures+1,failed_at=UTC_TIMESTAMP(3)
                    """,c.orderId);
                log.warn("Retrying payment {} after {}",c.orderId,ex.getClass().getSimpleName());
            }
        }
    }

    void complete(Command c,Result result) {
        if (result==null || !c.orderId.equals(result.orderId) || result.total!=c.total || result.refunded!=c.refund)
            throw new IllegalStateException("Payment result mismatch");
        tx.executeWithoutResult(t->{
            var id=c.orderId;
            String state=db.queryForObject("SELECT state FROM dining_order WHERE id=? FOR UPDATE",String.class,id);
            if (c.refundNo==null) {
                boolean cancelled="CANCELLED".equals(state);
                if (db.update("""
                    UPDATE dining_payment SET state=?,paid_at=UTC_TIMESTAMP(3),retry_at=UTC_TIMESTAMP(3)
                    WHERE order_id=? AND state='PAYING'
                    """,cancelled?"REFUNDING":"PAID",id)==0) return;
                if (!cancelled && db.update("UPDATE dining_order SET state='PENDING' WHERE id=? AND state='PAYING'",id)!=1)
                    throw new IllegalStateException("Unexpected order state");
            } else {
                if (db.update("""
                    UPDATE dining_payment SET state=? WHERE order_id=? AND state='REFUNDING' AND refund_cent=?
                    """,c.total==c.refund?"REFUNDED":"PARTIALLY_REFUNDED",id,c.refund)==0) return;
                if ("DONE".equals(state)) {
                    if (db.update("""
                        UPDATE dining_refund SET state='REFUNDED',updated_at=UTC_TIMESTAMP(3)
                        WHERE order_id=? AND state='PROCESSING' AND amount=?
                        """,id,c.refund)!=1) throw new IllegalStateException("Unexpected refund state");
                    db.update("""
                        INSERT INTO dining_refund_event(order_id,actor,state,note,created_at)
                        VALUES(?,0,'REFUNDED','模拟微信退款完成，未发生真实转账',UTC_TIMESTAMP(3))
                        """,id);
                }
            }
            db.update("UPDATE dining_payment_watch SET failures=0 WHERE order_id=?",id);
        });
    }
}
