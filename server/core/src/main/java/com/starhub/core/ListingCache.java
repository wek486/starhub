package com.starhub.core;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Redis cache for the public detail of an ON_SALE listing, keyed by viewer campus and id.
 *
 * <ul>
 * <li>Values live 60–90 s (random), "not visible" lives 5 s.</li>
 * <li>Every invalidation bumps a per-listing generation. A loader snapshots the generation
 *     before reading MySQL and may only write back if it is unchanged, so a slow reader can
 *     never re-insert an older version or a stale "not visible" after a commit.</li>
 * <li>Concurrent misses for one key share one MySQL read per JVM, and one per cluster via a
 *     short token lock. Waiters give up after a bounded wait and read MySQL directly.</li>
 * <li>Any Redis error falls back to MySQL and bypasses the cache for a few seconds. The campus
 *     check and authentication never depend on the cache.</li>
 * </ul>
 */
@Component
public class ListingCache {
    private static final Logger log = LoggerFactory.getLogger(ListingCache.class);
    static final String PREFIX = "starhub:v2:listing:";
    static final long TTL_MIN = 60_000, TTL_MAX = 90_000, NULL_TTL = 5_000;
    static final long LOCK_MS = 3_000, GEN_TTL = 600_000, BYPASS_MS = 5_000;
    static final long WAIT_STEP_MS = 40, WAIT_STEPS = 15, FOLLOWER_WAIT_MS = 2_000;
    private static final String NONE = "~";

    /** Redis operations used by the cache. Abstracted so the race rules can be unit tested. */
    interface Backend {
        String get(String key);
        String generation(String key);
        boolean lock(String key, String token, long millis);
        void unlock(String key, String token);
        /** Writes only when the generation still equals expected. */
        boolean fill(String key, String generation, String expected, String value, long millis);
        /** Bumps the generation and deletes the value atomically. */
        void evict(String key, String generation, long generationMillis);
        void delete(String key);
    }

    /** Serialised form. Keeps image keys, which Listing hides from JSON. */
    record Entry(String id, String title, String description, long priceCent, String categoryId, String categoryName,
                 String publishedAt, String status, int version, String reason, String campusId, String sellerId,
                 String imageKeys) {
        static Entry of(Listing l) {
            return new Entry(l.id(), l.title(), l.description(), l.priceCent(), l.categoryId(), l.categoryName(),
                l.publishedAt() == null ? null : l.publishedAt().toString(), l.status(), l.version(), l.reason(),
                l.campusId(), l.sellerId(), l.imageKeys());
        }

        Listing listing() {
            return new Listing(id, title, description, priceCent, categoryId, categoryName,
                publishedAt == null ? null : LocalDateTime.parse(publishedAt), status, version, reason, campusId,
                sellerId, imageKeys);
        }
    }

    private record Hit(Listing value) {}

    private final Backend backend;
    private final ObjectMapper json;
    private final boolean enabled;
    private final LongSupplier clock;
    private final ConcurrentHashMap<String, CompletableFuture<Listing>> inflight = new ConcurrentHashMap<>();
    private volatile long bypassUntil;
    final AtomicLong hits = new AtomicLong(), nullHits = new AtomicLong(), misses = new AtomicLong(),
        coalesced = new AtomicLong(), waitHits = new AtomicLong(), waitTimeouts = new AtomicLong(),
        loads = new AtomicLong(), fills = new AtomicLong(), fillRejected = new AtomicLong(),
        bypassed = new AtomicLong(), errors = new AtomicLong(), evictions = new AtomicLong(),
        evictErrors = new AtomicLong(), corrupt = new AtomicLong();

    @Autowired
    ListingCache(StringRedisTemplate redis, ObjectMapper json,
                 @Value("${starhub.listing-cache.enabled:true}") boolean enabled) {
        this(new RedisBackend(redis), json, enabled, System::currentTimeMillis);
    }

    ListingCache(Backend backend, ObjectMapper json, boolean enabled, LongSupplier clock) {
        this.backend = backend;
        this.json = json;
        this.enabled = enabled && backend != null;
        this.clock = clock;
    }

    static ListingCache disabled() {
        return new ListingCache(null, null, false, System::currentTimeMillis);
    }

    boolean enabled() {
        return enabled;
    }

    static String data(long campus, long id) { return PREFIX + "{" + id + "}:d:" + campus; }
    static String generation(long id) { return PREFIX + "{" + id + "}:g"; }
    static String lock(long campus, long id) { return PREFIX + "{" + id + "}:l:" + campus; }

    static long ttl() {
        return ThreadLocalRandom.current().nextLong(TTL_MIN, TTL_MAX + 1);
    }

    public Listing get(long campus, long id, Supplier<Listing> loader) {
        if (!enabled) return loader.get();
        if (clock.getAsLong() < bypassUntil) {
            bypassed.incrementAndGet();
            return direct(loader);
        }
        String key = data(campus, id);
        Hit cached;
        try {
            cached = read(key, campus, id);
        } catch (RuntimeException failure) {
            failed(failure);
            return direct(loader);
        }
        if (cached != null) return cached.value();
        misses.incrementAndGet();
        var mine = new CompletableFuture<Listing>();
        var leader = inflight.putIfAbsent(key, mine);
        if (leader != null) {
            coalesced.incrementAndGet();
            try {
                return leader.get(FOLLOWER_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException slow) {
                waitTimeouts.incrementAndGet();
                return direct(loader);
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof RuntimeException runtime) throw runtime;
                throw new IllegalStateException(failed.getCause());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return direct(loader);
            }
        }
        try {
            Listing value = load(key, campus, id, loader);
            mine.complete(value);
            return value;
        } catch (RuntimeException failure) {
            mine.completeExceptionally(failure);
            throw failure;
        } finally {
            inflight.remove(key, mine);
        }
    }

    private Listing direct(Supplier<Listing> loader) {
        loads.incrementAndGet();
        return loader.get();
    }

    private Hit read(String key, long campus, long id) {
        String raw = backend.get(key);
        if (raw == null) return null;
        if (NONE.equals(raw)) {
            nullHits.incrementAndGet();
            return new Hit(null);
        }
        Listing listing = null;
        try {
            listing = json.readValue(raw, Entry.class).listing();
        } catch (RuntimeException malformed) {
            // fall through to delete
        }
        // A value must belong to this key. Anything else is discarded, never served.
        if (listing == null || !Long.toString(campus).equals(listing.campusId()) || !Long.toString(id).equals(listing.id())
                || !"ON_SALE".equals(listing.status())) {
            corrupt.incrementAndGet();
            backend.delete(key);
            return null;
        }
        hits.incrementAndGet();
        return new Hit(listing);
    }

    private Listing load(String key, long campus, long id, Supplier<Listing> loader) {
        String expected, token = UUID.randomUUID().toString(), lock = lock(campus, id);
        boolean owner;
        try {
            expected = backend.generation(generation(id));
            owner = backend.lock(lock, token, LOCK_MS);
        } catch (RuntimeException failure) {
            failed(failure);
            return direct(loader);
        }
        if (!owner) {
            // Another instance is loading. Wait a bounded time for its value, then read MySQL.
            for (int i = 0; i < WAIT_STEPS; i++) {
                try {
                    Thread.sleep(WAIT_STEP_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
                try {
                    Hit hit = read(key, campus, id);
                    if (hit != null) {
                        waitHits.incrementAndGet();
                        return hit.value();
                    }
                } catch (RuntimeException failure) {
                    failed(failure);
                    break;
                }
            }
            waitTimeouts.incrementAndGet();
            return direct(loader);
        }
        try {
            // The previous owner may have filled the key between our first read and our lock.
            try {
                Hit late = read(key, campus, id);
                if (late != null) return late.value();
            } catch (RuntimeException failure) {
                failed(failure);
                return direct(loader);
            }
            Listing value = direct(loader);
            boolean invalidated = false;
            try {
                String encoded = value == null ? NONE : json.writeValueAsString(Entry.of(value));
                if (backend.fill(key, generation(id), expected, encoded, value == null ? NULL_TTL : ttl()))
                    fills.incrementAndGet();
                else {
                    fillRejected.incrementAndGet();
                    invalidated = true;
                }
            } catch (RuntimeException failure) {
                failed(failure);
            }
            // Do not complete the shared future with a value known to predate a commit.
            return invalidated ? direct(loader) : value;
        } finally {
            try {
                backend.unlock(lock, token);
            } catch (RuntimeException failure) {
                failed(failure);
            }
        }
    }

    private void failed(RuntimeException failure) {
        errors.incrementAndGet();
        long now = clock.getAsLong();
        if (now >= bypassUntil) log.warn("Listing cache unavailable, reading MySQL for {} ms: {}", BYPASS_MS, failure.toString());
        bypassUntil = now + BYPASS_MS;
    }

    /** Throws on Redis failure so a message consumer can retry. */
    public void evict(long campus, long id) {
        if (backend == null) return;
        backend.evict(data(campus, id), generation(id), GEN_TTL);
        inflight.remove(data(campus, id));
        evictions.incrementAndGet();
    }

    /** Used after commit. A failure is retried by the ListingChanged cache queue. */
    public void evictQuietly(long campus, long id) {
        try {
            evict(campus, id);
        } catch (RuntimeException failure) {
            evictErrors.incrementAndGet();
            log.warn("Listing cache eviction failed for {}, the cache queue will retry: {}", id, failure.toString());
        }
    }

    Map<String, Object> stats() {
        var result = new LinkedHashMap<String, Object>();
        result.put("enabled", enabled);
        result.put("bypassing", clock.getAsLong() < bypassUntil);
        for (var entry : List.of(Map.entry("hits", hits), Map.entry("nullHits", nullHits), Map.entry("misses", misses),
                Map.entry("coalesced", coalesced), Map.entry("waitHits", waitHits), Map.entry("waitTimeouts", waitTimeouts),
                Map.entry("loads", loads), Map.entry("fills", fills), Map.entry("fillRejected", fillRejected),
                Map.entry("bypassed", bypassed), Map.entry("errors", errors), Map.entry("evictions", evictions),
                Map.entry("evictErrors", evictErrors), Map.entry("corrupt", corrupt)))
            result.put(entry.getKey(), entry.getValue().get());
        return result;
    }

    void reset() {
        for (var counter : List.of(hits, nullHits, misses, coalesced, waitHits, waitTimeouts, loads, fills, fillRejected,
                bypassed, errors, evictions, evictErrors, corrupt)) counter.set(0);
    }

    static final class RedisBackend implements Backend {
        private static final DefaultRedisScript<Long> FILL = new DefaultRedisScript<>("""
            local current = redis.call('GET', KEYS[2])
            if not current then current = '0' end
            if current ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
            return 1
            """, Long.class);
        private static final DefaultRedisScript<Long> EVICT = new DefaultRedisScript<>("""
            redis.call('INCR', KEYS[2])
            redis.call('PEXPIRE', KEYS[2], ARGV[1])
            redis.call('DEL', KEYS[1])
            return 1
            """, Long.class);
        // Only the holder's token can delete the lock, so an expired holder never removes a newer lock.
        private static final DefaultRedisScript<Long> UNLOCK = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """, Long.class);
        private final StringRedisTemplate redis;

        RedisBackend(StringRedisTemplate redis) {
            this.redis = redis;
        }

        public String get(String key) { return redis.opsForValue().get(key); }

        public String generation(String key) {
            String value = redis.opsForValue().get(key);
            return value == null ? "0" : value;
        }

        public boolean lock(String key, String token, long millis) {
            return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, token, Duration.ofMillis(millis)));
        }

        public void unlock(String key, String token) { redis.execute(UNLOCK, List.of(key), token); }

        public boolean fill(String key, String generation, String expected, String value, long millis) {
            Long result = redis.execute(FILL, List.of(key, generation), expected, value, Long.toString(millis));
            return result != null && result == 1;
        }

        public void evict(String key, String generation, long generationMillis) {
            redis.execute(EVICT, List.of(key, generation), Long.toString(generationMillis));
        }

        public void delete(String key) { redis.delete(key); }
    }
}
