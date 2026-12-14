package com.starhub.marketing;

import com.starhub.common.EventInbox;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.dao.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * RabbitMQ → MySQL. Each ClaimAccepted event is applied in one transaction: create or lock the
 * claim row, reuse a terminal result, check ownership and the campaign window with the Redis
 * acceptance time, decrement stock with {@code remaining > 0}, insert the voucher, mark success and
 * write the result event. The message is acknowledged only after the commit, so a crash in between
 * redelivers it and the second run finds the terminal row.
 * <p>
 * V0.8: events carry the recovery epoch they were admitted under. The stock decrement is conditional
 * on that epoch not being older than the campaign's, so an event that was still travelling when an
 * administrator rebuilt the Redis keys can never issue a voucher behind the rebuilt counters: it is
 * parked as RECONCILING / STALE_EPOCH for a human. Around each batch the worker writes a BUSY/IDLE
 * marker to Redis, so recovery can see messages that RabbitMQ holds unacknowledged for it.
 */
@Component
public class ClaimWorker {
    private static final Logger log = LoggerFactory.getLogger(ClaimWorker.class);
    static final int MAX_ATTEMPTS = 8;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final EventInbox inbox;
    private final boolean enabled;
    private final Faults faults;
    private final Reservations markers;
    private final String consumer;
    private final Map<String, Integer> attempts = new ConcurrentHashMap<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("claim-worker").factory());
    private int committed;
    private int acked;
    private int failures;
    private boolean busy;
    private long idleWritten;

    @org.springframework.beans.factory.annotation.Autowired
    ClaimWorker(JdbcTemplate db, PlatformTransactionManager manager, ObjectMapper json, Environment env,
                ClaimQueue queue, Reservations markers, Faults faults,
                @Value("${starhub.marketing.worker.enabled:true}") boolean enabled) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.json = json;
        this.enabled = enabled && queue.enabled();
        this.faults = faults;
        this.markers = markers;
        String host;
        try {
            host = java.net.InetAddress.getLocalHost().getHostName();
        } catch (java.net.UnknownHostException unknown) {
            host = "localhost";
        }
        this.consumer = host + ":" + env.getProperty("server.port", "8130");
        this.inbox = this.enabled ? new EventInbox(env::getRequiredProperty, ClaimQueue.QUEUE, ClaimQueue.TYPE) : null;
    }

    /** Without Redis markers and without fault injection: used by the H2 tests and manual retries. */
    ClaimWorker(JdbcTemplate db, PlatformTransactionManager manager, ObjectMapper json, Environment env,
                ClaimQueue queue, boolean enabled) {
        this(db, manager, json, env, queue, null, Faults.none(), enabled);
    }

    public enum Result { SUCCEEDED, FAILED, REUSED, RECONCILING }

    @PostConstruct
    void start() {
        if (enabled) worker.scheduleWithFixedDelay(this::poll, 500, 100, TimeUnit.MILLISECONDS);
        else log.warn("Claim worker disabled on this instance");
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
        try {
            // Let a running poll finish first, or it could write its marker again after we removed it.
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (inbox != null) inbox.close();
        if (markers != null && enabled) {
            try {
                markers.forgetWorker(consumer);
            } catch (RuntimeException ignored) {
                // a stale marker only delays a recovery check; it expires by age
            }
        }
    }

    /** BUSY from the first fetched message until the batch is acknowledged; IDLE heartbeat otherwise. */
    private void mark(boolean nowBusy) {
        if (markers == null) return;
        long now = System.currentTimeMillis();
        if (nowBusy == busy && (nowBusy || now - idleWritten < 5000)) return;
        try {
            markers.markWorker(consumer, nowBusy);
            busy = nowBusy;
            if (!nowBusy) idleWritten = now;
        } catch (RuntimeException redisDown) {
            // Recovery treats a missing or stale marker conservatively (see Recovery).
        }
    }

    private void poll() {
        try {
            inbox.poll(body -> {
                mark(true);
                handle(body);
            });
            mark(false);
            failures = 0;
        } catch (Exception ex) {
            // The inbox closed its channel: every unacknowledged message is back in the queue.
            mark(false);
            int n = ++failures;
            log.warn("Claim worker paused ({}): {}", n, ex.toString());
            try {
                Thread.sleep(Math.min(10_000, 250L << Math.min(n, 6)));
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            }
        }
    }

    void handle(byte[] body) throws Exception {
        StreamRelay.ClaimEvent event;
        try {
            event = json.readValue(body, StreamRelay.ClaimEvent.class);
        } catch (RuntimeException malformed) {
            throw new IllegalArgumentException("Malformed claim event", malformed);
        }
        if (event == null || event.requestId() == null || !Reservations.REQUEST.matcher(event.requestId()).matches()
                || Reservations.campaignOf(event.requestId()) != event.campaignId() || event.userId() <= 0)
            throw new IllegalArgumentException("Invalid claim event");
        if (faults.holdBeforeCommitMs > 0) {
            log.error("Fault injection: holding {} unacknowledged for {} ms", event.requestId(), faults.holdBeforeCommitMs);
            Thread.sleep(faults.holdBeforeCommitMs);
        }
        Result result = applyWithRetry(event);
        // V0.15: logged under the claim's HTTP request ID (EventInbox restores it from the message).
        log.info("claim {} campaign={} result={}", event.requestId(), event.campaignId(), result);
        if (faults.haltAfterCommit > 0 && result != Result.REUSED && ++committed >= faults.haltAfterCommit) {
            log.error("Fault injection: halting after commit, before ACK of {}", event.requestId());
            Runtime.getRuntime().halt(70);
        }
        if (faults.ackLostEvery > 0 && result != Result.REUSED && ++acked % faults.ackLostEvery == 0) {
            // Committed, but the ACK never reaches the broker: the channel is dropped and redelivers.
            log.error("Fault injection: dropping the ACK of committed {}", event.requestId());
            throw new IllegalStateException("Fault injection: ACK lost after commit");
        }
    }

    /** Short, bounded in-process retries for transient failures; afterwards the broker redelivers. */
    Result applyWithRetry(StreamRelay.ClaimEvent event) throws Exception {
        for (int round = 1; ; round++) {
            try {
                Result result = apply(event);
                attempts.remove(event.requestId());
                return result;
            } catch (TransientDataAccessException | RecoverableDataAccessException | TransactionException
                     | DataAccessResourceFailureException transientFailure) {
                if (round >= 3) {
                    int seen = attempts.merge(event.requestId(), 1, Integer::sum);
                    if (seen >= MAX_ATTEMPTS) return reconcile(event, transientFailure);
                    throw transientFailure;
                }
                Thread.sleep(100L << round);
            }
        }
    }

    /** One logical attempt. A unique-key race rolls back first and then reads the committed result. */
    Result apply(StreamRelay.ClaimEvent event) {
        try {
            return tx.execute(status -> issue(event));
        } catch (DuplicateKeyException race) {
            return tx.execute(status -> afterConflict(event));
        }
    }

    record Row(long campaignId, long userId, String state) {}
    record Window(long campusId, String state, Instant start, Instant end, Instant expires, int epoch) {
        Window(long campusId, String state, Instant start, Instant end, Instant expires) {
            this(campusId, state, start, end, expires, 1);
        }
    }

    /** V0.7 entries have no epoch (0): they belong to the first generation. */
    static int epochOf(StreamRelay.ClaimEvent event) {
        return event.epoch() <= 0 ? 1 : event.epoch();
    }

    /** Pure decision on whether an accepted reservation may become a voucher. Null means yes. */
    static String reject(Window campaign, StreamRelay.ClaimEvent event) {
        if (campaign == null || "DRAFT".equals(campaign.state())) return "CAMPAIGN_UNAVAILABLE";
        if (campaign.campusId() != event.campusId()) return "CAMPUS_MISMATCH";
        Instant accepted = Instant.ofEpochMilli(event.acceptedAt());
        if (accepted.isBefore(campaign.start()) || !accepted.isBefore(campaign.end())) return "OUTSIDE_WINDOW";
        return null;
    }

    private Result issue(StreamRelay.ClaimEvent event) {
        insertRow(event);
        Row row = db.queryForObject("SELECT campaign_id,user_id,state FROM claim_request WHERE request_id=? FOR UPDATE",
                (rs, n) -> new Row(rs.getLong(1), rs.getLong(2), rs.getString(3)), event.requestId());
        if (row.campaignId() != event.campaignId() || row.userId() != event.userId())
            throw new IllegalArgumentException("Claim event does not match the stored request owner");
        if (!"PROCESSING".equals(row.state())) return Result.REUSED;
        Window campaign = db.query("""
            SELECT campus_id,state,start_at,end_at,voucher_expires_at,epoch FROM campaign WHERE id=?
            """, (rs, n) -> new Window(rs.getLong(1), rs.getString(2), Campaigns.utc(rs, "start_at"),
                Campaigns.utc(rs, "end_at"), Campaigns.utc(rs, "voucher_expires_at"), rs.getInt(6)), event.campaignId())
                .stream().findFirst().orElse(null);
        String rejected = reject(campaign, event);
        if (rejected != null) return fail(event, rejected, "PENDING");
        int epoch = epochOf(event);
        if (epoch < campaign.epoch()) return stale(event);
        Integer held = db.query("SELECT 1 FROM voucher WHERE campaign_id=? AND user_id=?",
                (rs, n) -> 1, event.campaignId(), event.userId()).stream().findFirst().orElse(null);
        if (held != null) return fail(event, "ALREADY_HOLDER", "VERIFY");
        // The epoch condition makes the decrement wait for, and then respect, a concurrent rebuild
        // that holds the campaign row lock.
        if (db.update("""
                UPDATE campaign SET remaining=remaining-1,updated_at=UTC_TIMESTAMP(3)
                WHERE id=? AND remaining>0 AND epoch<=?
                """, event.campaignId(), epoch) != 1) {
            Integer now = db.queryForObject("SELECT epoch FROM campaign WHERE id=?", Integer.class, event.campaignId());
            if (now != null && epoch < now) return stale(event);
            return fail(event, "SOLD_OUT", "VERIFY");
        }
        long voucher = ThreadLocalRandom.current().nextLong(1_000_000, 9_000_000_000_000_000L);
        db.update("""
            INSERT INTO voucher(id,campaign_id,user_id,request_id,code,state,expires_at,created_at)
            VALUES(?,?,?,?,?,'ISSUED',?,UTC_TIMESTAMP(3))
            """, voucher, event.campaignId(), event.userId(), event.requestId(), code(),
                Campaigns.db(campaign.expires()));
        db.update("""
            UPDATE claim_request SET state='SUCCEEDED',reason=NULL,voucher_id=?,updated_at=UTC_TIMESTAMP(3)
            WHERE request_id=? AND state='PROCESSING'
            """, voucher, event.requestId());
        resultEvent(event, "CLAIM_SUCCEEDED", "voucher=" + voucher);
        return Result.SUCCEEDED;
    }

    private Result afterConflict(StreamRelay.ClaimEvent event) {
        // The failed transaction was rolled back completely, including its claim row.
        insertRow(event);
        String state = db.queryForObject("SELECT state FROM claim_request WHERE request_id=? FOR UPDATE",
                String.class, event.requestId());
        if (!"PROCESSING".equals(state)) return Result.REUSED;
        boolean holder = !db.query("SELECT 1 FROM voucher WHERE campaign_id=? AND user_id=?",
                (rs, n) -> 1, event.campaignId(), event.userId()).isEmpty();
        if (holder) return fail(event, "ALREADY_HOLDER", "VERIFY");
        // Neither the request nor the user owns a voucher: a random code collided. Try again.
        throw new TransientDataAccessResourceException("Voucher code collision");
    }

    private void insertRow(StreamRelay.ClaimEvent event) {
        db.update("""
            INSERT IGNORE INTO claim_request(request_id,campaign_id,user_id,campus_id,state,accepted_at,trace_id,
                epoch,created_at,updated_at)
            VALUES(?,?,?,?,'PROCESSING',?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
            """, event.requestId(), event.campaignId(), event.userId(), event.campusId(),
                LocalDateTime.ofInstant(Instant.ofEpochMilli(event.acceptedAt()), ZoneOffset.UTC), trace(event),
                epochOf(event));
    }

    /**
     * An event admitted before the last rebuild. The rebuilt Redis counters do not contain it, so
     * issuing would make Redis and MySQL disagree, and returning a place it never held in the new
     * generation would overstate the stock. Neither happens: a human decides (Anomalies CLOSE).
     */
    private Result stale(StreamRelay.ClaimEvent event) {
        db.update("""
            UPDATE claim_request SET state='RECONCILING',reason='STALE_EPOCH',updated_at=UTC_TIMESTAMP(3)
            WHERE request_id=? AND state='PROCESSING'
            """, event.requestId());
        resultEvent(event, "CLAIM_STALE", "epoch=" + epochOf(event));
        log.error("Claim {} admitted under epoch {} arrived after a rebuild; parked for verification",
                event.requestId(), epochOf(event));
        return Result.RECONCILING;
    }

    private Result fail(StreamRelay.ClaimEvent event, String reason, String compensation) {
        db.update("""
            UPDATE claim_request SET state='FAILED',reason=?,updated_at=UTC_TIMESTAMP(3)
            WHERE request_id=? AND state='PROCESSING'
            """, reason, event.requestId());
        db.update("""
            INSERT IGNORE INTO claim_compensation(request_id,campaign_id,user_id,state,reason,created_at,updated_at)
            VALUES(?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
            """, event.requestId(), event.campaignId(), event.userId(), compensation, reason);
        resultEvent(event, "CLAIM_FAILED", reason);
        if ("VERIFY".equals(compensation)) log.error("Claim {} failed with {}; needs verification", event.requestId(), reason);
        return Result.FAILED;
    }

    /** Gives up after repeated transient failures: marks the request for verification. */
    private Result reconcile(StreamRelay.ClaimEvent event, Exception cause) throws Exception {
        try {
            tx.executeWithoutResult(status -> {
                db.update("""
                    INSERT IGNORE INTO claim_request(request_id,campaign_id,user_id,campus_id,state,reason,accepted_at,
                        trace_id,epoch,created_at,updated_at)
                    VALUES(?,?,?,?,'RECONCILING','RETRY_EXHAUSTED',?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    """, event.requestId(), event.campaignId(), event.userId(), event.campusId(),
                        LocalDateTime.ofInstant(Instant.ofEpochMilli(event.acceptedAt()), ZoneOffset.UTC), trace(event),
                        epochOf(event));
                db.update("""
                    UPDATE claim_request SET state='RECONCILING',reason='RETRY_EXHAUSTED',updated_at=UTC_TIMESTAMP(3)
                    WHERE request_id=? AND state='PROCESSING'
                    """, event.requestId());
            });
        } catch (RuntimeException stillDown) {
            throw cause;
        }
        attempts.remove(event.requestId());
        log.error("Claim {} moved to RECONCILING after {} attempts", event.requestId(), MAX_ATTEMPTS, cause);
        return Result.RECONCILING;
    }

    private void resultEvent(StreamRelay.ClaimEvent event, String type, String detail) {
        db.update("""
            INSERT IGNORE INTO campaign_event(campaign_id,request_id,type,detail,trace_id,created_at)
            VALUES(?,?,?,?,?,UTC_TIMESTAMP(3))
            """, event.campaignId(), event.requestId(), type, detail, trace(event));
    }

    private static String trace(StreamRelay.ClaimEvent event) {
        String trace = event.traceId() == null || event.traceId().isBlank() ? event.requestId() : event.traceId();
        return trace.length() > 64 ? trace.substring(0, 64) : trace;
    }

    private static final char[] ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();

    /** Voucher codes are bearer credentials at the counter: drawn from a CSPRNG (V0.8). */
    private static final java.security.SecureRandom CODES = new java.security.SecureRandom();

    static String code() {
        var random = CODES;
        char[] out = new char[12];
        for (int i = 0; i < out.length; i++) out[i] = ALPHABET[random.nextInt(ALPHABET.length)];
        return new String(out);
    }
}
