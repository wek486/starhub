package com.starhub.im;

import java.time.Instant;
import java.util.List;
import java.util.function.LongConsumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Transactional outbox of push events. {@link #add} runs inside the business transaction; only after
 * the commit is the new row handed to the dispatcher (TransactionSynchronization.afterCommit), so
 * nothing is ever pushed for a rolled-back message. If that immediate attempt fails or the instance
 * dies, the row is still PENDING and the scheduled relay of any instance publishes it once
 * next_attempt_at has passed (first after first-retry-ms, then with exponential backoff).
 */
@Component
public class Outbox {
    record Row(long id, String eventId, String type, long conversationId, long refId, long actorId, String recipients,
               int attempts) {
        List<Long> recipientIds() {
            return java.util.Arrays.stream(recipients.split(",")).map(Long::valueOf).toList();
        }
    }

    private final JdbcTemplate db;
    private final long firstRetryMs, maxBackoffMs;
    private volatile LongConsumer afterCommit = id -> {};

    Outbox(JdbcTemplate db, @Value("${starhub.im.outbox.first-retry-ms}") long firstRetryMs,
           @Value("${starhub.im.outbox.max-backoff-ms}") long maxBackoffMs) {
        this.db = db;
        this.firstRetryMs = firstRetryMs;
        this.maxBackoffMs = maxBackoffMs;
    }

    void onCommitted(LongConsumer dispatcher) {
        this.afterCommit = dispatcher;
    }

    /** Must be called inside a transaction. */
    long add(String type, long conversationId, long refId, long actorId, String recipients, Instant now) {
        var keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
        db.update(connection -> {
            var ps = connection.prepareStatement("""
                    INSERT INTO outbox(event_id,type,conversation_id,ref_id,actor_id,recipients,state,attempts,next_attempt_at,created_at)
                    VALUES(?,?,?,?,?,?,'PENDING',0,?,?)
                    """, java.sql.Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, Chats.newEventId());
            ps.setString(2, type);
            ps.setLong(3, conversationId);
            ps.setLong(4, refId);
            ps.setLong(5, actorId);
            ps.setString(6, recipients);
            ps.setObject(7, Chats.db(now.plusMillis(firstRetryMs)));
            ps.setObject(8, Chats.db(now));
            return ps;
        }, keys);
        var row = keys.getKeyList().get(0);
        Object key = row.containsKey("id") ? row.get("id") : row.containsKey("ID") ? row.get("ID") : row.values().iterator().next();
        long id = ((Number) key).longValue();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    afterCommit.accept(id);
                }
            });
        }
        return id;
    }

    /** Claims a row for one publish attempt: only one claimer per lease (due=true for the relay path). */
    boolean claim(long id, boolean due, Instant now) {
        String sql = "UPDATE outbox SET attempts = attempts + 1, next_attempt_at = ? WHERE id = ? AND state = 'PENDING'"
                + (due ? " AND next_attempt_at <= ?" : "");
        Object lease = Chats.db(now.plusMillis(firstRetryMs));
        return (due ? db.update(sql, lease, id, Chats.db(now)) : db.update(sql, lease, id)) == 1;
    }

    Row row(long id) {
        List<Row> rows = db.query("SELECT id, event_id, type, conversation_id, ref_id, actor_id, recipients, attempts FROM outbox WHERE id = ?",
                (rs, n) -> new Row(rs.getLong("id"), rs.getString("event_id"), rs.getString("type"), rs.getLong("conversation_id"),
                        rs.getLong("ref_id"), rs.getLong("actor_id"), rs.getString("recipients"), rs.getInt("attempts")), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    void sent(long id, Instant now) {
        db.update("UPDATE outbox SET state = 'SENT', published_at = ? WHERE id = ? AND state = 'PENDING'", Chats.db(now), id);
    }

    void retryLater(long id, int attempts, Instant now) {
        long backoff = Math.min(maxBackoffMs, firstRetryMs * (1L << Math.min(10, Math.max(0, attempts - 1))));
        db.update("UPDATE outbox SET next_attempt_at = ? WHERE id = ? AND state = 'PENDING'", Chats.db(now.plusMillis(backoff)), id);
    }

    List<Long> due(Instant now, int batch) {
        return db.queryForList("SELECT id FROM outbox WHERE state = 'PENDING' AND next_attempt_at <= ? ORDER BY id LIMIT ?",
                Long.class, Chats.db(now), batch);
    }

    long pending() {
        return db.queryForObject("SELECT COUNT(*) FROM outbox WHERE state = 'PENDING'", Long.class);
    }
}
