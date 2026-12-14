package com.starhub.marketing;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.InetAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Forwards accepted reservations from each campaign's Redis Stream to RabbitMQ. An entry is XACKed
 * only after the broker confirmed a persistent, routed message. Entries left pending by a crashed
 * or restarted relay (any instance) are taken over with XCLAIM once idle for {@code claim-idle}.
 * A confirm lost after publishing makes the entry go out again: the consumer is idempotent.
 */
@Component
public class StreamRelay {
    private static final Logger log = LoggerFactory.getLogger(StreamRelay.class);
    private final StringRedisTemplate redis;
    private final ClaimQueue queue;
    private final Campaigns campaigns;
    private final ObjectMapper json;
    private final boolean enabled;
    private final Duration claimIdle;
    private final Faults faults;
    private final String consumer;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("claim-relay").factory());
    private List<Long> active = List.of();
    private long refreshed;
    private int published;
    private int confirmed;
    private volatile int failures;

    StreamRelay(StringRedisTemplate redis, ClaimQueue queue, Campaigns campaigns, ObjectMapper json,
                @Value("${starhub.marketing.relay.enabled:true}") boolean enabled,
                @Value("${starhub.marketing.relay.claim-idle-ms:15000}") long claimIdle,
                Faults faults, @Value("${server.port:8130}") int port) throws Exception {
        this.redis = redis;
        this.queue = queue;
        this.campaigns = campaigns;
        this.json = json;
        this.enabled = enabled && queue.enabled();
        this.claimIdle = Duration.ofMillis(claimIdle);
        this.faults = faults;
        // Stable per host and port: a restarted instance first re-sends its own pending entries.
        this.consumer = InetAddress.getLocalHost().getHostName() + ":" + port;
    }

    /**
     * Event carried from the stream to the consumer. Times are epoch milliseconds (Redis clock).
     * epoch (V0.8, schema 2) is the recovery generation the request was admitted under; 0 means a
     * V0.7 entry without the field and is treated as epoch 1.
     */
    public record ClaimEvent(String eventId, String type, int schemaVersion, String requestId, long campaignId,
                             long userId, long campusId, long acceptedAt, String traceId, String streamId,
                             int epoch) {}

    static ClaimEvent event(String streamId, Map<?, ?> fields) {
        String request = String.valueOf(fields.get("requestId"));
        Object epoch = fields.get("epoch");
        return new ClaimEvent(request, ClaimQueue.TYPE, 2, request,
                Long.parseLong(String.valueOf(fields.get("campaignId"))),
                Long.parseLong(String.valueOf(fields.get("userId"))),
                Long.parseLong(String.valueOf(fields.get("campusId"))),
                Long.parseLong(String.valueOf(fields.get("acceptedAt"))),
                String.valueOf(fields.get("traceId")), streamId,
                epoch == null ? 0 : Integer.parseInt(String.valueOf(epoch)));
    }

    @PostConstruct
    void start() {
        if (enabled) worker.scheduleWithFixedDelay(this::drain, 500, 100, TimeUnit.MILLISECONDS);
        else log.warn("Claim relay disabled on this instance");
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    private void drain() {
        try {
            if (System.currentTimeMillis() - refreshed > 2000) {
                active = campaigns.streaming();
                refreshed = System.currentTimeMillis();
            }
            for (long campaign : active) {
                if (worker.isShutdown()) return;
                relay(campaign);
            }
            failures = 0;
        } catch (Exception ex) {
            // Back off on broker or Redis failure; entries stay pending and are retried.
            int n = ++failures;
            log.warn("Claim relay paused ({}): {}", n, ex.toString());
            try {
                Thread.sleep(Math.min(5000, 200L << Math.min(n, 5)));
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void relay(long campaign) throws Exception {
        String key = Reservations.stream(campaign);
        if (!"stream".equals(type(key))) return;
        ensureGroup(key);
        takeOver(key);
        var me = Consumer.from(Reservations.GROUP, consumer);
        // Own pending entries first (unacknowledged after a failure or restart), then new ones.
        forward(key, redis.opsForStream().read(me, StreamReadOptions.empty().count(100),
                StreamOffset.create(key, ReadOffset.from("0"))));
        forward(key, redis.opsForStream().read(me, StreamReadOptions.empty().count(100),
                StreamOffset.create(key, ReadOffset.lastConsumed())));
    }

    private String type(String key) {
        var type = redis.type(key);
        return type == null ? "none" : type.code();
    }

    private void ensureGroup(String key) {
        try {
            var groups = redis.opsForStream().groups(key);
            for (int i = 0; i < groups.size(); i++) if (Reservations.GROUP.equals(groups.get(i).groupName())) return;
            redis.opsForStream().createGroup(key, ReadOffset.from("0"), Reservations.GROUP);
        } catch (RuntimeException race) {
            if (!String.valueOf(race.getMessage()).contains("BUSYGROUP")) throw race;
        }
    }

    private void takeOver(String key) {
        PendingMessages pending = redis.opsForStream().pending(key, Reservations.GROUP, Range.unbounded(), 100);
        List<RecordId> stale = new ArrayList<>();
        for (PendingMessage p : pending) {
            if (!consumer.equals(p.getConsumerName()) && p.getElapsedTimeSinceLastDelivery().compareTo(claimIdle) >= 0)
                stale.add(p.getId());
        }
        if (stale.isEmpty()) return;
        redis.opsForStream().claim(key, Reservations.GROUP, consumer, claimIdle, stale.toArray(RecordId[]::new));
        log.info("Took over {} pending claim events on {}", stale.size(), key);
    }

    private void forward(String key, List<MapRecord<String, Object, Object>> records) throws Exception {
        if (records == null) return;
        for (var record : records) {
            if (record.getValue() == null || record.getValue().isEmpty()) {
                // Trimmed entry still in the pending list: nothing left to send.
                redis.opsForStream().acknowledge(key, Reservations.GROUP, record.getId());
                continue;
            }
            ClaimEvent event;
            try {
                event = event(record.getId().getValue(), record.getValue());
            } catch (RuntimeException malformed) {
                log.error("Malformed stream entry {} {} left pending for diagnosis", key, record.getId());
                continue;
            }
            queue.publish(event.requestId(), json.writeValueAsBytes(event), event.traceId());
            if (faults.confirmLostEvery > 0 && ++confirmed % faults.confirmLostEvery == 0) {
                // The broker has the message, but this relay behaves as if the confirm timed out:
                // the entry stays pending and goes out again (a duplicate the consumer must absorb).
                log.error("Fault injection: confirm treated as lost for {}", event.requestId());
                throw new java.io.IOException("Fault injection: publisher confirm lost");
            }
            if (faults.haltAfterPublish > 0 && ++published >= faults.haltAfterPublish) {
                log.error("Fault injection: halting after publish, before XACK of {}", event.requestId());
                Runtime.getRuntime().halt(71);
            }
            redis.opsForStream().acknowledge(key, Reservations.GROUP, record.getId());
        }
    }
}
