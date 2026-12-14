package com.starhub.core;

import com.starhub.common.*;
import java.time.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@RestController
class OrderNotices {
    private final JdbcTemplate db;

    OrderNotices(JdbcTemplate db) { this.db=db; }

    record Notice(String orderId, String state, Instant occurredAt, String title, String side) {}

    @GetMapping("/api/v1/me/notices")
    ApiResponse<List<Notice>> recent(@AuthenticationPrincipal StudentSession session,
                                     @RequestAttribute String requestId) {
        return ApiResponse.ok(db.query("""
            SELECT n.order_id,n.state,n.occurred_at,o.snapshot->>'$.title',
                   IF(o.buyer_id=n.user_id,'buyer','seller')
            FROM order_notice n JOIN trade_order o ON o.id=n.order_id
            WHERE n.user_id=? AND n.user_id IN (o.buyer_id,o.seller_id)
            ORDER BY n.occurred_at DESC,n.event_id DESC LIMIT 20
            """,(rs,i)->new Notice(rs.getString(1),rs.getString(2),
                rs.getObject(3,LocalDateTime.class).toInstant(ZoneOffset.UTC),
                rs.getString(4),rs.getString(5)),session.userId()),requestId);
    }
}

@Component
@ConditionalOnProperty(name="starhub.outbox.enabled",havingValue="true")
class OrderNoticeConsumer {
    private final EventInbox inbox;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    OrderNoticeConsumer(Environment env, JdbcTemplate db, ObjectMapper json) {
        this.db=db;
        this.json=json;
        inbox=new EventInbox(env::getRequiredProperty,"starhub.orders","OrderChanged");
    }

    @jakarta.annotation.PreDestroy
    void close() { inbox.close(); }

    @Scheduled(fixedDelay=1000)
    void consume() throws Exception {
        inbox.poll(body -> {
            String eventId, state;
            long orderId;
            LocalDateTime timestamp;
            try {
                var event=json.readTree(body);
                var order=event.required("payload");
                eventId=UUID.fromString(event.required("eventId").asString()).toString();
                orderId=Long.parseLong(order.required("id").asString());
                state=order.required("state").asString();
                if (!"OrderChanged".equals(event.required("type").asString()) ||
                        event.required("schemaVersion").asInt()!=1 || orderId<=0 ||
                        event.required("aggregateId").asLong()!=orderId ||
                        event.required("version").asInt()!=OutboxWriter.orderVersion(state))
                    throw new IllegalArgumentException();
                timestamp=LocalDateTime.ofInstant(Instant.parse(event.required("occurredAt").asString()),ZoneOffset.UTC);
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("Invalid order event",invalid);
            }
            // Both recipients and idempotency keys commit in a single statement.
            db.update("""
                INSERT INTO order_notice(user_id,event_id,order_id,state,occurred_at)
                SELECT IF(r.side=1,o.buyer_id,o.seller_id),?,o.id,?,?
                FROM trade_order o CROSS JOIN (SELECT 1 side UNION ALL SELECT 2) r
                WHERE o.id=?
                ON DUPLICATE KEY UPDATE order_notice.state=order_notice.state
                """,eventId,state,timestamp,orderId);
        });
    }
}
