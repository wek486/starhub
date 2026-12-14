package com.starhub.im;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Publishes committed outbox rows through the {@link Router}. The after-commit path runs on a small
 * pool (so pushes may overtake each other; clients order by seq), the scheduled relay picks up rows
 * whose attempt failed or whose instance died. A row is marked SENT only after the routing call
 * returned; delivery to the browser is at-least-once and de-duplicated by (conversation, seq).
 * Frames (server to client):
 * <pre>
 * {"t":"msg","c":"12","m":{message}}            new message (also to the sender's other devices)
 * {"t":"read","c":"12","u":"3","readSeq":40}    a member's read cursor moved
 * {"t":"conv","c":"12"}                           a conversation was opened (refresh the list)
 * </pre>
 * Test-only faults (starhub.im.fault.*): drop every Nth push but mark it SENT (a lost push), publish
 * every Nth twice (a duplicate), fail every Nth attempt (retried by the relay), delay each push by up to
 * N ms (reordering).
 */
@Component
class Dispatcher {
    private static final Logger log = LoggerFactory.getLogger(Dispatcher.class);
    private final Outbox outbox;
    private final Chats chats;
    private final Router router;
    private final ObjectMapper json;
    private final int batch;
    private final long dropEvery, duplicateEvery, failEvery, delayMax;
    private final AtomicLong attempts = new AtomicLong();
    private final ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "im-push");
        t.setDaemon(true);
        return t;
    });

    Dispatcher(Outbox outbox, Chats chats, Router router, ObjectMapper json,
               @Value("${starhub.im.outbox.batch}") int batch,
               @Value("${starhub.im.fault.drop-push-every:0}") long dropEvery,
               @Value("${starhub.im.fault.duplicate-push-every:0}") long duplicateEvery,
               @Value("${starhub.im.fault.fail-publish-every:0}") long failEvery,
               @Value("${starhub.im.fault.delay-push-max-ms:0}") long delayMax) {
        this.outbox = outbox;
        this.chats = chats;
        this.router = router;
        this.json = json;
        this.batch = batch;
        this.dropEvery = dropEvery;
        this.duplicateEvery = duplicateEvery;
        this.failEvery = failEvery;
        this.delayMax = delayMax;
        outbox.onCommitted(id -> pool.execute(() -> attempt(id, false)));
    }

    @PreDestroy
    void stop() {
        pool.shutdown();
    }

    @Scheduled(fixedDelayString = "${starhub.im.outbox.relay-ms}", initialDelay = 1000)
    void relay() {
        try {
            for (long id : outbox.due(Chats.now(), batch)) attempt(id, true);
        } catch (RuntimeException unavailable) {
            log.warn("Outbox relay pass failed: {}", unavailable.getClass().getSimpleName());
        }
    }

    String frame(Outbox.Row row) {
        Map<String, Object> f = new LinkedHashMap<>();
        String c = Long.toString(row.conversationId());
        switch (row.type()) {
            case "MESSAGE" -> {
                var message = chats.messageById(row.refId());
                if (message == null) return null;
                f.put("t", "msg");
                f.put("c", c);
                f.put("m", message);
            }
            case "READ" -> {
                f.put("t", "read");
                f.put("c", c);
                f.put("u", Long.toString(row.actorId()));
                f.put("readSeq", row.refId());
            }
            default -> {
                f.put("t", "conv");
                f.put("c", c);
            }
        }
        return json.writeValueAsString(f);
    }

    void attempt(long id, boolean due) {
        Instant now = Chats.now();
        Outbox.Row row = null;
        try {
            if (!outbox.claim(id, due, now)) return;
            row = outbox.row(id);
            String frame = frame(row);
            if (frame != null) {
                long n = attempts.incrementAndGet();
                if (failEvery > 0 && n % failEvery == 0) {
                    log.warn("Fault injection: publish of outbox {} fails (attempt {})", id, row.attempts());
                    throw new IllegalStateException("fault injection: fail-publish");
                }
                if (delayMax > 0) Thread.sleep(ThreadLocalRandom.current().nextLong(delayMax + 1));
                if (dropEvery > 0 && n % dropEvery == 0) {
                    log.warn("Fault injection: push of outbox {} dropped (marked sent)", id);
                } else {
                    router.push(row.recipientIds(), frame);
                    if (duplicateEvery > 0 && n % duplicateEvery == 0) {
                        log.warn("Fault injection: push of outbox {} duplicated", id);
                        router.push(row.recipientIds(), frame);
                    }
                }
            }
            outbox.sent(id, Chats.now());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failed) {
            log.warn("Outbox {} publish failed: {}", id, failed.getClass().getSimpleName());
            try {
                outbox.retryLater(id, row == null ? 1 : row.attempts(), Chats.now());
            } catch (RuntimeException ignored) {
                // the lease expires and the relay retries anyway
            }
        }
    }
}
