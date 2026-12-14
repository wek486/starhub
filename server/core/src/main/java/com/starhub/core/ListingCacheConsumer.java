package com.starhub.core;

import com.starhub.common.EventInbox;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Second subscriber of ListingChanged with its own durable queue, so it never competes with
 * the search consumer. It only deletes and re-fences the cache entry, so duplicate and
 * out-of-order events are harmless: the next read always comes from MySQL.
 * A Redis failure leaves the message unacknowledged and it is redelivered.
 */
@Component
@ConditionalOnProperty(name = "starhub.outbox.enabled", havingValue = "true")
class ListingCacheConsumer {
    static final String QUEUE = "starhub.listing-cache";
    private final EventInbox inbox;
    private final ListingCache cache;
    private final ObjectMapper json;

    ListingCacheConsumer(Environment env, ListingCache cache, ObjectMapper json) {
        this.cache = cache;
        this.json = json;
        inbox = new EventInbox(env::getRequiredProperty, QUEUE, "ListingChanged");
    }

    @jakarta.annotation.PreDestroy
    void close() { inbox.close(); }

    record Target(long campus, long id) {}

    Target parse(byte[] body) {
        try {
            var event = json.readTree(body);
            long id = event.required("aggregateId").asLong();
            long campus = Long.parseLong(event.required("campusId").asString());
            if (!"ListingChanged".equals(event.required("type").asString()) || id <= 0 || campus <= 0)
                throw new IllegalArgumentException();
            return new Target(campus, id);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid listing event", invalid);
        }
    }

    @Scheduled(fixedDelay = 1000)
    void consume() throws Exception {
        inbox.poll(body -> {
            var target = parse(body);
            cache.evict(target.campus(), target.id());
        });
    }
}
