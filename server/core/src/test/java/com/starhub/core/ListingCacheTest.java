package com.starhub.core;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class ListingCacheTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicLong clock = new AtomicLong(1_000_000);

    /** Same semantics as the Lua scripts, with a switch to simulate Redis being down. */
    static class Memory implements ListingCache.Backend {
        final ConcurrentHashMap<String, String> values = new ConcurrentHashMap<>();
        final Map<String, Long> ttl = new ConcurrentHashMap<>();
        volatile boolean down;

        private void check() { if (down) throw new org.springframework.data.redis.RedisConnectionFailureException("down"); }
        public String get(String key) { check(); return values.get(key); }
        public String generation(String key) { check(); return values.getOrDefault(key, "0"); }
        public boolean lock(String key, String token, long millis) { check(); return values.putIfAbsent(key, token) == null; }
        public void unlock(String key, String token) { check(); values.remove(key, token); }
        public synchronized boolean fill(String key, String generation, String expected, String value, long millis) {
            check();
            if (!values.getOrDefault(generation, "0").equals(expected)) return false;
            values.put(key, value);
            ttl.put(key, millis);
            return true;
        }
        public synchronized void evict(String key, String generation, long millis) {
            check();
            values.merge(generation, "1", (a, b) -> Long.toString(Long.parseLong(a) + 1));
            values.remove(key);
        }
        public void delete(String key) { check(); values.remove(key); }
    }

    private static Listing listing(long id, long campus, long price) {
        return new Listing(Long.toString(id), "台灯", "宿舍自取", price, "3", "生活", LocalDateTime.of(2026, 12, 1, 8, 0),
            "ON_SALE", 2, null, Long.toString(campus), "3", "a1,b2");
    }

    private ListingCache cache(Memory memory) {
        return new ListingCache(memory, json, true, clock::get);
    }

    @Test void cachesValuesAndMissesWithTheirTtl() {
        var memory = new Memory();
        var cache = cache(memory);
        var loads = new AtomicInteger();
        var first = cache.get(1, 101, () -> { loads.incrementAndGet(); return listing(101, 1, 900); });
        var second = cache.get(1, 101, () -> { loads.incrementAndGet(); return null; });
        assertEquals(first, second);
        assertEquals(List.of(new Listing.Image("a1", "/api/v1/media/a1"), new Listing.Image("b2", "/api/v1/media/b2")),
            second.images());
        long ttl = memory.ttl.get(ListingCache.data(1, 101));
        assertTrue(ttl >= 60_000 && ttl <= 90_000, "ttl " + ttl);
        assertNull(cache.get(2, 101, () -> { loads.incrementAndGet(); return null; }));
        assertNull(cache.get(2, 101, () -> { loads.incrementAndGet(); return listing(101, 1, 1); }));
        assertEquals(5_000L, memory.ttl.get(ListingCache.data(2, 101)));
        assertEquals(2, loads.get());
        assertEquals(1L, cache.stats().get("hits"));
        assertEquals(1L, cache.stats().get("nullHits"));
    }

    @Test void commitDuringLoadCannotBackfillOldValue() {
        var memory = new Memory();
        var cache = cache(memory);
        // Reader loads v1; the writer commits v2 and evicts before the reader writes back.
        var reads = new AtomicInteger();
        var fresh = cache.get(1, 7, () -> {
            if (reads.incrementAndGet() > 1) return listing(7, 1, 200);
            cache.evict(1, 7);
            return listing(7, 1, 100);
        });
        assertEquals(200, fresh.priceCent());
        assertEquals(2, reads.get());
        assertNull(memory.values.get(ListingCache.data(1, 7)), "stale value must not be cached");
        assertEquals(1L, cache.stats().get("fillRejected"));
        assertEquals(200, cache.get(1, 7, () -> listing(7, 1, 200)).priceCent());
        assertEquals(200, cache.get(1, 7, () -> listing(7, 1, 300)).priceCent());
    }

    @Test void approvedListingIsNotHiddenByAnEarlierNotFound() {
        var memory = new Memory();
        var cache = cache(memory);
        // A read that saw "not visible" races with the approval commit.
        assertNull(cache.get(1, 9, () -> { cache.evict(1, 9); return null; }));
        assertEquals(500, cache.get(1, 9, () -> listing(9, 1, 500)).priceCent());
        // A cached "not visible" is replaced right after eviction.
        cache.evict(1, 10);
        assertNull(cache.get(1, 10, () -> null));
        assertNull(cache.get(1, 10, () -> listing(10, 1, 1)));
        cache.evict(1, 10);
        assertEquals(1, cache.get(1, 10, () -> listing(10, 1, 1)).priceCent());
    }

    @Test void concurrentMissesShareOneLoad() throws Exception {
        var memory = new Memory();
        var cache = cache(memory);
        var loads = new AtomicInteger();
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(64);
        try {
            var futures = new ArrayList<Future<Listing>>();
            for (int i = 0; i < 200; i++) futures.add(pool.submit(() -> {
                start.await();
                return cache.get(1, 55, () -> {
                    loads.incrementAndGet();
                    try { Thread.sleep(150); } catch (InterruptedException e) { throw new RuntimeException(e); }
                    return listing(55, 1, 10);
                });
            }));
            start.countDown();
            for (var f : futures) assertEquals(10, f.get(10, TimeUnit.SECONDS).priceCent());
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, loads.get(), "one MySQL read for a hot key");
        assertNull(memory.values.get(ListingCache.lock(1, 55)), "lock released");
    }

    @Test void lateLeaderUsesValueFilledBeforeItsLock() {
        var memory = new Memory() {
            int reads;
            @Override public String get(String key) {
                // First read misses; the previous leader fills right after it.
                if (key.equals(ListingCache.data(1, 4)) && reads++ == 0) {
                    String value = super.get(key);
                    values.put(key, json.writeValueAsString(ListingCache.Entry.of(listing(4, 1, 44))));
                    return value;
                }
                return super.get(key);
            }
        };
        var cache = cache(memory);
        assertEquals(44, cache.get(1, 4, () -> { throw new AssertionError("must not reload"); }).priceCent());
        assertNull(memory.values.get(ListingCache.lock(1, 4)), "lock released");
        assertEquals(0L, cache.stats().get("loads"));
    }

    @Test void anotherInstanceHoldingTheLockOnlyDelaysBriefly() {
        var memory = new Memory();
        var cache = cache(memory);
        memory.values.put(ListingCache.lock(1, 5), "other-instance");
        long started = System.nanoTime();
        assertEquals(3, cache.get(1, 5, () -> listing(5, 1, 3)).priceCent());
        long waited = (System.nanoTime() - started) / 1_000_000;
        assertTrue(waited < 1_500, "bounded wait, took " + waited);
        assertEquals(1L, cache.stats().get("waitTimeouts"));
        assertEquals("other-instance", memory.values.get(ListingCache.lock(1, 5)), "never deletes a lock it does not own");
        assertNull(memory.values.get(ListingCache.data(1, 5)), "only the lock owner fills");
        // The owner's value is used as soon as it appears.
        var second = new Memory();
        second.values.put(ListingCache.lock(1, 6), "other");
        var waiting = cache(second);
        new Thread(() -> {
            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            second.values.put(ListingCache.data(1, 6), json.writeValueAsString(ListingCache.Entry.of(listing(6, 1, 66))));
        }).start();
        assertEquals(66, waiting.get(1, 6, () -> { throw new AssertionError("should use the owner's value"); }).priceCent());
    }

    @Test void redisFailureFallsBackToMysqlAndBypassesBriefly() {
        var memory = new Memory();
        var cache = cache(memory);
        memory.down = true;
        assertEquals(1, cache.get(1, 3, () -> listing(3, 1, 1)).priceCent());
        assertNull(cache.get(2, 3, () -> null), "campus isolation comes from MySQL, not from the cache");
        assertEquals(1L, cache.stats().get("errors"));
        assertEquals(1L, cache.stats().get("bypassed"));
        assertEquals(true, cache.stats().get("bypassing"));
        memory.down = false;
        clock.addAndGet(ListingCache.BYPASS_MS + 1);
        cache.get(1, 3, () -> listing(3, 1, 1));
        assertEquals(1L, cache.stats().get("fills"));
        memory.down = true;
        cache.evictQuietly(1, 3);
        assertEquals(1L, cache.stats().get("evictErrors"));
        assertThrows(RuntimeException.class, () -> cache.evict(1, 3), "the queue consumer must see the failure");
    }

    @Test void foreignOrMalformedValuesAreDiscarded() {
        var memory = new Memory();
        var cache = cache(memory);
        memory.values.put(ListingCache.data(2, 8), json.writeValueAsString(ListingCache.Entry.of(listing(8, 1, 9))));
        memory.values.put(ListingCache.data(1, 9), "{not json");
        assertNull(cache.get(2, 8, () -> null), "a campus-1 value under a campus-2 key is never served");
        assertEquals(4, cache.get(1, 9, () -> listing(9, 1, 4)).priceCent());
        assertEquals(2L, cache.stats().get("corrupt"));
    }

    @Test void disabledCacheReadsMysqlEveryTime() {
        var cache = new ListingCache(new Memory(), json, false, clock::get);
        var loads = new AtomicInteger();
        for (int i = 0; i < 3; i++) cache.get(1, 1, () -> { loads.incrementAndGet(); return null; });
        assertEquals(3, loads.get());
        assertEquals(0, ListingCache.disabled().get(1, 1, () -> listing(1, 1, 0)).priceCent());
    }

    @Test void consumerAcceptsListingEventsAndQuarantinesOthers() {
        var env = new StandardEnvironment();
        var config = new HashMap<String, Object>();
        for (var e : Map.of("host", "127.0.0.1", "port", "1", "username", "t", "password", "t", "virtual-host", "/").entrySet())
            config.put("spring.rabbitmq." + e.getKey(), e.getValue());
        env.getPropertySources().addFirst(new MapPropertySource("t", config));
        var consumer = new ListingCacheConsumer(env, ListingCache.disabled(), json);
        try {
            var target = consumer.parse("""
                {"eventId":"e","type":"ListingChanged","aggregateId":"9123456789012345678","campusId":"2","version":3,
                 "payload":{"priceCent":"bad"}}""".getBytes());
            assertEquals(new ListingCacheConsumer.Target(2, 9123456789012345678L), target);
            for (String bad : List.of("{}", "not json", """
                    {"type":"OrderChanged","aggregateId":"1","campusId":"1"}""", """
                    {"type":"ListingChanged","aggregateId":"1","campusId":"x"}"""))
                assertThrows(IllegalArgumentException.class, () -> consumer.parse(bad.getBytes()), bad);
        } finally {
            consumer.close();
        }
    }
}
