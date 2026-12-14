package com.starhub.core;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name="starhub.outbox.enabled", havingValue="true")
class OutboxRelay {
    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final RabbitPublisher publisher;
    private final ObjectMapper json;
    private final int limit;
    // Keep broker outages independent of the order expiry scheduler.
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("outbox-relay").factory());

    OutboxRelay(JdbcTemplate db, PlatformTransactionManager manager, RabbitPublisher publisher,
                ObjectMapper json, @Value("${starhub.outbox.max-attempts:8}") int limit) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.publisher = publisher;
        this.json = json;
        this.limit = limit;
    }

    @PostConstruct
    void start() {
        worker.scheduleWithFixedDelay(this::drain, 0, 500, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    record Event(String eventId, String type, int schemaVersion, String aggregateId, long version,
                 String campusId, Instant occurredAt, String traceId, JsonNode payload) {}

    record Claim(String id, String type, String aggregate, Long version, String campus, Instant created,
                 String trace, String payload, int attempts, String token) {
        Event event(ObjectMapper json) {
            JsonNode data = json.readTree(payload);
            // V0.4 rows have neither a version column value nor a trace ID.
            boolean order = "OrderChanged".equals(type);
            long revision = version != null ? version : order
                    ? OutboxWriter.orderVersion(data.get("state").asString()) : data.get("version").asLong();
            return new Event(id, type, 1, aggregate, revision, order ? campus : data.get("campusId").asString(),
                    created, trace == null ? id : trace, data);
        }
    }

    private Claim claim() {
        String token = UUID.randomUUID().toString();
        var rows = db.query("""
            SELECT e.*, (SELECT campus_id FROM trade_order WHERE id=e.aggregate_id
                          AND e.event_type='OrderChanged') AS campus
            FROM outbox e WHERE state IN ('PENDING','SENDING')
              AND (next_retry_at IS NULL OR next_retry_at<=UTC_TIMESTAMP(3))
            ORDER BY created_at,event_id LIMIT 1 FOR UPDATE SKIP LOCKED
            """, (rs, n) -> new Claim(rs.getString("event_id"), rs.getString("event_type"),
                rs.getString("aggregate_id"), rs.getObject("version", Long.class), rs.getString("campus"),
                rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                rs.getString("trace_id"), rs.getString("payload"), rs.getInt("attempts"), token));
        if (rows.isEmpty()) return null;
        Claim row = rows.getFirst();
        db.update("""
            UPDATE outbox SET state='SENDING',lease_token=?,next_retry_at=UTC_TIMESTAMP(3)+INTERVAL 30 SECOND
            WHERE event_id=?
            """, token, row.id());
        return row;
    }

    private void drain() {
        try {
            for (int i = 0; i < 50 && !worker.isShutdown(); i++) {
                Claim row = tx.execute(status -> claim());
                if (row == null) return;
                try {
                    publisher.publish(row.id(), row.type(), json.writeValueAsBytes(row.event(json)), row.trace());
                } catch (Exception ex) {
                    retry(row, ex);
                    return;
                }
                db.update("""
                    UPDATE outbox SET state='SENT',lease_token=NULL,next_retry_at=NULL,
                        sent_at=UTC_TIMESTAMP(3),last_error=NULL
                    WHERE event_id=? AND state='SENDING' AND lease_token=?
                    """, row.id(), row.token());
            }
        } catch (RuntimeException ex) {
            log.error("Outbox scan failed", ex);
        }
    }

    static int delay(int failures) {
        return 1 << Math.min(8, failures);
    }

    private void retry(Claim row, Exception ex) {
        boolean exhausted = row.attempts() + 1 >= limit;
        int affected = db.update("""
            UPDATE outbox SET state=?,attempts=attempts+1,last_error=?,lease_token=NULL,
                next_retry_at=IF(?,NULL,UTC_TIMESTAMP(3)+INTERVAL ? SECOND)
            WHERE event_id=? AND state='SENDING' AND lease_token=?
            """, exhausted ? "DEAD" : "PENDING", ex.getClass().getSimpleName(), exhausted,
                delay(row.attempts()), row.id(), row.token());
        if (affected == 0) return;
        if (exhausted) log.error("Outbox event {} DEAD after {} attempts", row.id(), limit, ex);
        else log.warn("Outbox event {} will retry ({})", row.id(), ex.getClass().getSimpleName());
    }
}
