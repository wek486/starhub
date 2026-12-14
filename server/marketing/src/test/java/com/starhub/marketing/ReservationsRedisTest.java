package com.starhub.marketing;

import java.io.File;
import java.net.ServerSocket;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs the real Lua scripts against a throw-away redis-server started on a free loopback port
 * (no persistence). Skipped, and reported as skipped, when redis-server is not on PATH.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReservationsRedisTest {
    private Process server;
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private Reservations reservations;
    private final AtomicInteger ids = new AtomicInteger(1000);

    private static String executable() {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
            for (String name : List.of("redis-server.exe", "redis-server")) {
                File f = new File(dir, name);
                if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
            }
        }
        return null;
    }

    @BeforeAll
    void start() throws Exception {
        String exe = executable();
        assumeTrue(exe != null, "redis-server not on PATH");
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        server = new ProcessBuilder(exe, "--port", Integer.toString(port), "--bind", "127.0.0.1", "--save", "",
                "--appendonly", "no").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", port));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        for (int i = 0; ; i++) {
            try {
                if ("PONG".equals(redis.execute((org.springframework.data.redis.core.RedisCallback<String>) c -> c.ping())))
                    break;
            } catch (RuntimeException notYet) {
                if (i > 50) throw notYet;
            }
            Thread.sleep(100);
        }
        reservations = new Reservations(redis);
    }

    @AfterAll
    void stop() {
        if (factory != null) factory.destroy();
        if (server != null) server.destroyForcibly();
    }

    private Campaigns.Campaign campaign(int total, Instant start, Instant end, long campus) {
        long id = ids.incrementAndGet();
        return new Campaigns.Campaign(id, 1, "店", campus, "Asia/Shanghai", "t", "", start, end, end.plusSeconds(3600),
                total, total, "READY", null, 1, null);
    }

    private Campaigns.Campaign live(int total) {
        return campaign(total, Instant.now().minusSeconds(60), Instant.now().plusSeconds(3600), 1);
    }

    private Reservations.Admission claim(Campaigns.Campaign c, long user, String key) {
        return reservations.claim(c.id(), user, c.campusId(), key, Reservations.newRequestId(c.id()), "trace");
    }

    @Test
    void concurrentWarmupsNeverResetStock() throws Exception {
        var c = live(5);
        assertEquals("CREATED", reservations.warmup(c, Campaigns.expireAt(c), true));
        assertEquals(Reservations.Outcome.ACCEPTED, claim(c, 1, "key-00001").outcome());
        var pool = Executors.newFixedThreadPool(8);
        List<Future<String>> results = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            boolean first = i % 2 == 0;
            results.add(pool.submit(() -> reservations.warmup(c, Campaigns.expireAt(c), first)));
        }
        for (var r : results) assertEquals("KEPT", r.get());
        pool.shutdown();
        assertEquals(4L, reservations.stock(c.id()), "an allocated place must not be given away again");
        assertTrue(redis.getExpire(Reservations.key(c.id(), "stock")) > 0, "keys expire after the campaign");
        assertTrue(redis.getExpire(Reservations.key(c.id(), "users")) > 0);
    }

    @Test
    void thousandUsersFourAttemptsEachGetExactlyTheStock() throws Exception {
        var c = live(100);
        reservations.warmup(c, Campaigns.expireAt(c), true);
        var pool = Executors.newFixedThreadPool(32);
        Map<Reservations.Outcome, AtomicInteger> counts = new ConcurrentHashMap<>();
        Map<Long, Set<String>> accepted = new ConcurrentHashMap<>();
        List<Future<?>> jobs = new ArrayList<>();
        for (long user = 1; user <= 1000; user++) {
            for (int attempt = 0; attempt < 4; attempt++) {
                long u = user;
                // First try and one retry reuse the key; the other two retries switch keys.
                String key = attempt < 2 ? "first-" + u : "other-" + u + "-" + attempt;
                jobs.add(pool.submit(() -> {
                    var a = claim(c, u, key);
                    counts.computeIfAbsent(a.outcome(), k -> new AtomicInteger()).incrementAndGet();
                    if (a.requestId() != null) accepted.computeIfAbsent(u, k -> ConcurrentHashMap.newKeySet()).add(a.requestId());
                }));
            }
        }
        for (var job : jobs) job.get();
        pool.shutdown();
        assertEquals(100, counts.get(Reservations.Outcome.ACCEPTED).get());
        assertEquals(0L, reservations.stock(c.id()));
        assertEquals(100L, redis.opsForHash().size(Reservations.key(c.id(), "users")));
        assertEquals(100L, redis.opsForStream().size(Reservations.stream(c.id())));
        assertEquals(100, accepted.size(), "only winners ever see a request id");
        accepted.values().forEach(set -> assertEquals(1, set.size(), "every retry of a winner returns the same id"));
        assertEquals(4000, counts.values().stream().mapToInt(AtomicInteger::get).sum());
    }

    @Test
    void sameUserDifferentKeysHoldsOnePlace() throws Exception {
        var c = live(10);
        reservations.warmup(c, Campaigns.expireAt(c), true);
        var pool = Executors.newFixedThreadPool(16);
        List<Future<Reservations.Admission>> results = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            String key = "parallel-" + (i % 10);
            results.add(pool.submit(() -> claim(c, 77, key)));
        }
        Set<String> request = new HashSet<>();
        int winners = 0;
        for (var r : results) {
            var a = r.get();
            assertTrue(EnumSet.of(Reservations.Outcome.ACCEPTED, Reservations.Outcome.EXISTING,
                    Reservations.Outcome.DUPLICATE).contains(a.outcome()));
            if (a.outcome() == Reservations.Outcome.ACCEPTED) winners++;
            request.add(a.requestId());
        }
        pool.shutdown();
        assertEquals(1, winners);
        assertEquals(1, request.size());
        assertEquals(9L, reservations.stock(c.id()));
    }

    @Test
    void refusalsAreDistinctAndWriteNothing() {
        var early = campaign(5, Instant.now().plusSeconds(600), Instant.now().plusSeconds(1200), 1);
        reservations.warmup(early, Campaigns.expireAt(early), true);
        assertEquals(Reservations.Outcome.NOT_STARTED, claim(early, 1, "early-key-1").outcome());
        var late = campaign(5, Instant.now().minusSeconds(600), Instant.now().minusMillis(1), 1);
        reservations.warmup(late, Campaigns.expireAt(late), true);
        assertEquals(Reservations.Outcome.ENDED, claim(late, 1, "late-key-01").outcome());
        var c = live(1);
        reservations.warmup(c, Campaigns.expireAt(c), true);
        var other = reservations.claim(c.id(), 5, 2, "campus-key-1", Reservations.newRequestId(c.id()), "t");
        assertEquals(Reservations.Outcome.FORBIDDEN, other.outcome());
        assertEquals(Reservations.Outcome.ACCEPTED, claim(c, 1, "winner-key-1").outcome());
        assertEquals(Reservations.Outcome.SOLD_OUT, claim(c, 2, "loser-key-01").outcome());
        assertEquals(Reservations.Outcome.UNAVAILABLE, claim(live(1), 1, "no-warmup-1").outcome());
        assertEquals(1L, redis.opsForStream().size(Reservations.stream(c.id())));
        assertNull(reservations.holder(early.id(), 1));
    }

    @Test
    void corruptedOrMissingKeysPauseWithoutPartialWrites() {
        var c = live(3);
        reservations.warmup(c, Campaigns.expireAt(c), true);
        redis.opsForValue().set(Reservations.key(c.id(), "users"), "oops");
        var bad = claim(c, 1, "typed-key-01");
        assertEquals(Reservations.Outcome.UNAVAILABLE, bad.outcome());
        assertEquals("BAD_KEY_TYPE", bad.detail());
        assertEquals(3L, reservations.stock(c.id()));
        assertEquals(0L, redis.opsForStream().size(Reservations.stream(c.id())));
        redis.delete(Reservations.key(c.id(), "users"));
        redis.delete(Reservations.key(c.id(), "stock"));
        var missing = claim(c, 1, "typed-key-02");
        assertEquals("STOCK_MISSING", missing.detail());
        assertEquals("STOCK_MISSING", reservations.paused(c.id()));
        assertEquals("NEEDS_RECOVERY", reservations.warmup(c, Campaigns.expireAt(c), false),
                "a second warm-up must never recreate a lost counter");
        assertEquals(0L, redis.opsForStream().size(Reservations.stream(c.id())));
    }

    @Test
    void compensationReturnsOnceAndOnlyForTheMappedRequest() {
        var c = live(2);
        reservations.warmup(c, Campaigns.expireAt(c), true);
        var a = claim(c, 9, "comp-key-001");
        assertEquals(1L, reservations.stock(c.id()));
        assertEquals("MISMATCH", reservations.compensate(c.id(), 9, Reservations.newRequestId(c.id())));
        assertEquals("RETURNED", reservations.compensate(c.id(), 9, a.requestId()));
        assertEquals("ALREADY", reservations.compensate(c.id(), 9, a.requestId()));
        assertEquals(2L, reservations.stock(c.id()));
        assertNull(reservations.holder(c.id(), 9), "the user may try again with a new key");
        assertEquals("FAILED", reservations.pending(a.requestId()).state());
        var retry = claim(c, 9, "comp-key-001");
        assertEquals(Reservations.Outcome.EXISTING, retry.outcome(), "same key still names the failed request");
        assertEquals(Reservations.Outcome.ACCEPTED, claim(c, 9, "comp-key-002").outcome());
    }

    @Test
    void rebuildRestoresFromMysqlAndStaysPaused() {
        var c = live(5);
        reservations.warmup(c, Campaigns.expireAt(c), true);
        for (String part : List.of("meta", "stock", "users")) redis.delete(Reservations.key(c.id(), part));
        var after = new Campaigns.Campaign(c.id(), 1, "店", 1, "Asia/Shanghai", "t", "", c.startAt(), c.endAt(),
                c.voucherExpiresAt(), 5, 3, "LIVE", "REDIS_KEYS_MISSING", 2, Instant.now());
        assertEquals("REBUILT", reservations.rebuild(after, Campaigns.expireAt(after), 3, 2,
                Map.of(41L, c.id() + ".a", 42L, c.id() + ".b"), List.of()));
        assertEquals(3L, reservations.stock(c.id()));
        assertEquals("REBUILT", reservations.paused(c.id()));
        assertEquals(2, reservations.epoch(c.id()));
        assertEquals(0, reservations.released(c.id()));
        assertEquals(Reservations.Outcome.DUPLICATE, claim(after, 41, "holder-key-1").outcome());
        assertEquals(Reservations.Outcome.UNAVAILABLE, claim(after, 43, "paused-key-1").outcome());
        assertTrue(reservations.pause(c.id(), "0"));
        assertEquals(Reservations.Outcome.ACCEPTED, claim(after, 43, "resume-key-1").outcome());
    }

    private void deliver(long campaign) {
        redis.opsForStream().read(org.springframework.data.redis.connection.stream.Consumer.from(Reservations.GROUP, "t"),
                org.springframework.data.redis.connection.stream.StreamReadOptions.empty().count(100),
                org.springframework.data.redis.connection.stream.StreamOffset.create(Reservations.stream(campaign),
                        org.springframework.data.redis.connection.stream.ReadOffset.lastConsumed()));
    }

    @Test
    void rebuildRefusesWhileTheStreamStillCarriesWork() {
        var c = live(5);
        reservations.warmup(c, Campaigns.expireAt(c), true);
        var a = claim(c, 51, "stream-key-01");
        var paused = new Campaigns.Campaign(c.id(), 1, "店", 1, "Asia/Shanghai", "t", "", c.startAt(), c.endAt(),
                c.voucherExpiresAt(), 5, 5, "LIVE", "MANUAL", 2, Instant.now());
        assertEquals("NOT_PAUSED", reservations.rebuild(paused, Campaigns.expireAt(c), 5, 2, Map.of(), List.of()));
        reservations.pause(c.id(), "MANUAL");
        var state = reservations.streamState(c.id(), 100);
        assertEquals(1, state.undelivered());
        assertTrue(state.inFlightRequests().contains(a.requestId()));
        assertEquals("STREAM_UNDELIVERED", reservations.rebuild(paused, Campaigns.expireAt(c), 5, 2, Map.of(), List.of()));
        deliver(c.id());
        state = reservations.streamState(c.id(), 100);
        assertEquals(0, state.undelivered());
        assertEquals(1, state.pending());
        assertTrue(state.inFlightRequests().contains(a.requestId()), "read but not acknowledged is still in flight");
        assertEquals("STREAM_PENDING", reservations.rebuild(paused, Campaigns.expireAt(c), 5, 2, Map.of(), List.of()));
        var pending = redis.opsForStream().pending(Reservations.stream(c.id()), Reservations.GROUP,
                org.springframework.data.domain.Range.unbounded(), 10);
        pending.forEach(p -> redis.opsForStream().acknowledge(Reservations.stream(c.id()), Reservations.GROUP, p.getIdAsString()));
        assertEquals("REBUILT", reservations.rebuild(paused, Campaigns.expireAt(c), 5, 2, Map.of(), List.of(a.requestId())));
        assertEquals("LOST", reservations.pending(a.requestId()).state(), "admitted but never stored: claim again");
        assertNull(reservations.holder(c.id(), 51));
        assertEquals(5L, reservations.stock(c.id()));
    }

    @Test
    void claimsCarryTheEpochTheyWereAdmittedUnder() {
        var c = live(5);
        reservations.warmup(c, Campaigns.expireAt(c), true);
        claim(c, 61, "epoch-key-01");
        var first = redis.opsForStream().range(Reservations.stream(c.id()), org.springframework.data.domain.Range.unbounded());
        assertEquals("1", first.getLast().getValue().get("epoch"));
        assertEquals(1, StreamRelay.event(first.getLast().getId().getValue(), first.getLast().getValue()).epoch());
        reservations.pause(c.id(), "MANUAL");
        deliver(c.id());
        redis.opsForStream().pending(Reservations.stream(c.id()), Reservations.GROUP,
                org.springframework.data.domain.Range.unbounded(), 10)
                .forEach(p -> redis.opsForStream().acknowledge(Reservations.stream(c.id()), Reservations.GROUP, p.getIdAsString()));
        var rebuilt = new Campaigns.Campaign(c.id(), 1, "店", 1, "Asia/Shanghai", "t", "", c.startAt(), c.endAt(),
                c.voucherExpiresAt(), 5, 4, "LIVE", "MANUAL", 2, Instant.now(), 3);
        assertEquals("REBUILT", reservations.rebuild(rebuilt, Campaigns.expireAt(c), 4, 3, Map.of(61L, c.id() + ".x"), List.of()));
        reservations.pause(c.id(), "0");
        claim(c, 62, "epoch-key-02");
        var all = redis.opsForStream().range(Reservations.stream(c.id()), org.springframework.data.domain.Range.unbounded());
        assertEquals("3", all.getLast().getValue().get("epoch"));
        assertEquals(3, reservations.epoch(c.id()));
    }

    @Test
    void releaseFreesTheMappingWithoutReturningThePlaceOnce() {
        var c = live(3);
        reservations.warmup(c, Campaigns.expireAt(c), true);
        var a = claim(c, 71, "release-key-1");
        claim(c, 72, "release-key-2");
        assertEquals(1L, reservations.stock(c.id()));
        assertEquals("MISMATCH", reservations.release(c.id(), 71, Reservations.newRequestId(c.id())));
        assertEquals("RELEASED", reservations.release(c.id(), 71, a.requestId()));
        assertEquals("ALREADY", reservations.release(c.id(), 71, a.requestId()));
        assertEquals("ALREADY", reservations.compensate(c.id(), 71, a.requestId()), "never both closed and returned");
        assertEquals(1L, reservations.stock(c.id()), "the place is not returned");
        assertEquals(1, reservations.released(c.id()));
        assertNull(reservations.holder(c.id(), 71));
        assertEquals("NOT_HELD", reservations.release(c.id(), 73, Reservations.newRequestId(c.id())));
        long holders = redis.opsForHash().size(Reservations.key(c.id(), "users"));
        assertEquals(3, reservations.stock(c.id()) + holders + reservations.released(c.id()), "stock + holders + released = total");
        assertEquals(Reservations.Outcome.ACCEPTED, claim(c, 71, "release-key-3").outcome(), "the student may claim again");
    }

    @Test
    void workerMarkersAreSharedThroughRedis() {
        reservations.markWorker("host:1", true);
        assertTrue(reservations.workers().get("host:1").startsWith("BUSY|"));
        reservations.markWorker("host:1", false);
        assertTrue(reservations.workers().get("host:1").startsWith("IDLE|"));
        reservations.forgetWorker("host:1");
        assertFalse(reservations.workers().containsKey("host:1"));
    }

    @Test
    void idempotencyKeyIsBoundToOneCampaign() {
        assertTrue(reservations.bindKey(5, "scope-key-1", 10));
        assertTrue(reservations.bindKey(5, "scope-key-1", 10));
        assertFalse(reservations.bindKey(5, "scope-key-1", 11));
        assertTrue(reservations.bindKey(6, "scope-key-1", 11), "scope is per user");
    }
}
