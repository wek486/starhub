package com.starhub.marketing;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Recovery, reconciliation and anomaly handling end to end on the real Lua scripts (throw-away
 * redis-server) and the real schema (H2, MySQL mode). The relay is played by the test: it reads the
 * Stream with the relay group and hands the events to the real ClaimWorker transaction. RabbitMQ is
 * not part of this test: the queue reports ready=0 with an unknown unacked count, so unacked is
 * inferred from the workers' Redis markers exactly as on a broker without the management API.
 */
class RecoveryRedisTest {
    private TestDb t;
    private TestRedis r;
    private Reservations res;
    private Campaigns campaigns;
    private ClaimWorker worker;
    private Reconciler reconciler;
    private Recovery recovery;
    private Anomalies anomalies;
    private static final long ID = 9100;

    @BeforeEach
    void setUp() throws Exception {
        String exe = TestRedis.executable();
        assumeTrue(exe != null, "redis-server not on PATH");
        t = new TestDb();
        r = new TestRedis(exe);
        res = new Reservations(r.redis);
        var env = new StandardEnvironment();
        var queue = new ClaimQueue(env, false) {
            @Override
            QueueStats stats() {
                return new QueueStats(0, null, 1, "TEST_AMQP_READY_ZERO");
            }
        };
        var json = JsonMapper.builder().build();
        campaigns = new Campaigns(t.db, t.tx, res, queue, false);
        worker = new ClaimWorker(t.db, t.tx, json, env, queue, false);
        reconciler = new Reconciler(t.db, campaigns, res, r.redis, queue, json, 120_000, 600_000, false);
        var ops = new OpsLog(t.db);
        recovery = new Recovery(t.db, t.tx, campaigns, res, r.redis, reconciler, ops);
        anomalies = new Anomalies(t.db, t.tx, campaigns, res, worker, new Compensator(t.db, t.tx, res, false),
                reconciler, ops);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (r != null) r.close();
        if (t != null) t.close();
    }

    private void campaign(long id, int total) {
        Instant now = Instant.now();
        t.campaign(id, 1, total, total, now.minusSeconds(60), now.plusSeconds(3600), now.plusSeconds(86400));
        t.db.update("UPDATE campaign SET warmed_at=NULL,state='READY' WHERE id=?", id);
        campaigns.warmup(1, id, "warmup");
    }

    private String claim(long id, long user, String key) {
        var a = res.claim(id, user, 1, key, Reservations.newRequestId(id), "trace-" + user);
        assertEquals(Reservations.Outcome.ACCEPTED, a.outcome(), a.toString());
        return a.requestId();
    }

    /** Plays the relay and the broker: reads new entries; with apply, runs the worker and acknowledges. */
    private List<StreamRelay.ClaimEvent> relay(long id, boolean apply) throws Exception {
        List<StreamRelay.ClaimEvent> events = new ArrayList<>();
        var records = r.redis.opsForStream().read(Consumer.from(Reservations.GROUP, "test"),
                StreamReadOptions.empty().count(100), StreamOffset.create(Reservations.stream(id), ReadOffset.lastConsumed()));
        for (var rec : records) {
            var e = StreamRelay.event(rec.getId().getValue(), rec.getValue());
            events.add(e);
            if (apply) {
                worker.applyWithRetry(e);
                r.redis.opsForStream().acknowledge(Reservations.stream(id), Reservations.GROUP, rec.getId());
            }
        }
        return events;
    }

    private boolean check(Recovery.Preflight p, String name) {
        return p.checks().stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow().ok();
    }

    private void loseRedis(long id) {
        for (String part : List.of("meta", "stock", "users", "reqs", "idem", "stream", "returned", "released"))
            r.redis.delete(Reservations.key(id, part));
    }

    @Test
    void redisLossRecoveryFencesTheLateMessageAndStaysPausedUntilChecksPass() throws Exception {
        campaign(ID, 10);
        for (long u = 1; u <= 3; u++) claim(ID, u, "loss-key-" + u);
        relay(ID, true);
        String lateRequest = claim(ID, 4, "loss-key-4");
        var held = relay(ID, false);   // read by a relay, not yet published: pending in the group
        assertEquals(1, held.size());

        var busy = recovery.preflight(ID, "rebuild");
        assertFalse(busy.allowed());
        assertFalse(check(busy, "ADMISSION_PAUSED"));
        assertFalse(check(busy, "STREAM_DRAINED"), "pending entries block a rebuild");

        loseRedis(ID);
        res.markWorker("worker-a", true);
        var marker = recovery.preflight(ID, "rebuild");
        assertFalse(check(marker, "WORKERS_IDLE"), "a busy consumer may hold an unacked message");
        assertFalse(marker.allowed());
        assertThrows(ResponseStatusException.class, () -> recovery.rebuild(7, ID, "演练：Redis 数据丢失", "t1"));
        res.markWorker("worker-a", false);

        assertTrue(recovery.preflight(ID, "rebuild").allowed());
        assertThrows(ResponseStatusException.class, () -> recovery.rebuild(7, ID, " ", "t1"), "a reason is required");
        var rebuilt = recovery.rebuild(7, ID, "演练：Redis 数据丢失", "t1");
        assertEquals(2, rebuilt.epoch());
        assertEquals("REBUILT", rebuilt.pausedReason());
        assertEquals(7L, res.stock(ID));
        assertEquals("REBUILT", res.paused(ID));
        assertEquals(3, res.holders(ID).size());

        // The relay that held user 4's entry publishes it after the rebuild: fenced off.
        assertEquals(ClaimWorker.Result.RECONCILING, worker.applyWithRetry(held.getFirst()));
        assertEquals(0, t.count("SELECT COUNT(*) FROM voucher WHERE user_id=4"));
        assertEquals(7, t.count("SELECT remaining FROM campaign WHERE id=?", ID));

        var resume = recovery.preflight(ID, "resume");
        assertTrue(resume.allowed(), resume.toString());
        var resumed = recovery.resume(7, ID, "对账通过，恢复受理", "t2");
        assertNull(resumed.pausedReason());
        assertEquals("0", res.paused(ID));

        var list = anomalies.list(ID);
        var stale = list.stream().filter(a -> a.requestId().equals(lateRequest)).findFirst().orElseThrow();
        assertEquals("STALE_EPOCH", stale.category());
        assertEquals("MANUAL", stale.disposition());
        assertThrows(ResponseStatusException.class,
                () -> anomalies.act(7, new Anomalies.Action(null, lateRequest, "RETRY", "试图重试"), "t3"));
        var closed = anomalies.act(7, new Anomalies.Action(Long.toString(ID), lateRequest, "CLOSE", "旧纪元消息，学生重新领取"), "t3");
        assertEquals("FAILED/MANUAL_CLOSED", closed.after());

        String again = claim(ID, 4, "loss-key-4b");
        var events = relay(ID, true);
        assertEquals(2, events.getFirst().epoch());
        assertEquals("SUCCEEDED", t.db.queryForObject("SELECT state FROM claim_request WHERE request_id=?", String.class, again));
        assertEquals(4, t.count("SELECT COUNT(*) FROM voucher WHERE campaign_id=?", ID));
        var report = reconciler.reconcile(ID);
        assertTrue(report.ok(), report.problems().toString());
        assertEquals(0L, report.difference().get("unexplained"));
        assertEquals(List.of("CLOSE", "RESUME", "REBUILD"), t.db.queryForList(
                "SELECT action FROM ops_action WHERE campaign_id=? ORDER BY id DESC", String.class, ID));
    }

    @Test
    void manualVerificationReturnsOnlyWhenRedisIsBehindAndNeverTwice() throws Exception {
        campaign(ID + 1, 3);
        long id = ID + 1;
        claim(id, 1, "verify-key-1");
        String second = claim(id, 2, "verify-key-2");
        String third = claim(id, 3, "verify-key-3");
        var events = relay(id, false);
        worker.applyWithRetry(events.get(0));
        // Two failures the automatic flow could not settle: one needs a human, one is a plain return.
        for (String request : List.of(second, third)) {
            long user = request.equals(second) ? 2 : 3;
            t.db.update("""
                INSERT INTO claim_request(request_id,campaign_id,user_id,campus_id,state,reason,accepted_at,trace_id,epoch,
                    created_at,updated_at) VALUES(?,?,?,1,'FAILED','TEST',UTC_TIMESTAMP(3),'t',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, request, id, user);
            t.db.update("""
                INSERT INTO claim_compensation(request_id,campaign_id,user_id,state,reason,created_at,updated_at)
                VALUES(?,?,?,?,'TEST',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, request, id, user, request.equals(second) ? "VERIFY" : "PENDING");
        }
        var list = anomalies.list(id);
        assertEquals("NEEDS_VERIFY", list.stream().filter(a -> a.requestId().equals(second)).findFirst().orElseThrow().category());
        assertEquals("SAFE_RETRY", list.stream().filter(a -> a.requestId().equals(third)).findFirst().orElseThrow().disposition());

        assertEquals("DONE", anomalies.act(9, new Anomalies.Action(null, third, "RETRY", "自动补偿重试"), "a").after());
        assertEquals(1L, res.stock(id));
        assertThrows(ResponseStatusException.class,
                () -> anomalies.act(9, new Anomalies.Action(null, third, "RETRY", "重复重试"), "b"), "DONE is never retried");

        assertEquals("HELD", anomalies.act(9, new Anomalies.Action(null, second, "HOLD", "等待店长确认"), "c").after());
        var returned = anomalies.act(9, new Anomalies.Action(null, second, "RETURN", "核实未发券，退还名额"), "d");
        assertEquals("RETURNED", returned.result());
        assertEquals(2L, res.stock(id));
        assertThrows(ResponseStatusException.class,
                () -> anomalies.act(9, new Anomalies.Action(null, second, "RETURN", "再次退还"), "e"));
        assertThrows(ResponseStatusException.class,
                () -> anomalies.act(9, new Anomalies.Action(null, second, "CLOSE", "再关闭"), "f"));
        assertEquals(2L, res.stock(id), "returned exactly once");
        assertEquals(3, t.count("SELECT COUNT(*) FROM ops_action WHERE campaign_id=?", id), "refused actions change nothing");
    }

    @Test
    void returnIsRefusedWhenRedisIsAheadAndCloseKeepsTheInvariant() throws Exception {
        long id = ID + 2;
        campaign(id, 2);
        claim(id, 1, "close-key-1");
        String second = claim(id, 2, "close-key-2");
        // MySQL could issue only one: the second fails SOLD_OUT and needs verification.
        t.db.update("UPDATE campaign SET total=1,remaining=1 WHERE id=?", id);
        for (var e : relay(id, false)) worker.applyWithRetry(e);
        assertEquals("VERIFY", t.db.queryForObject("SELECT state FROM claim_compensation WHERE request_id=?", String.class, second));
        var refused = assertThrows(ResponseStatusException.class,
                () -> anomalies.act(9, new Anomalies.Action(null, second, "RETURN", "尝试退还"), "a"));
        assertTrue(refused.getReason().contains("超卖"));
        var closed = anomalies.act(9, new Anomalies.Action(null, second, "CLOSE", "超发占位，关闭不退还"), "b");
        assertEquals("RELEASED", closed.result());
        assertEquals(0L, res.stock(id));
        assertEquals(1, res.released(id));
        assertNull(res.holder(id, 2));
    }

    @Test
    void retryExhaustedClaimIsSafelyRetried() throws Exception {
        long id = ID + 3;
        campaign(id, 5);
        String request = claim(id, 1, "retry-key-1");
        var e = relay(id, false).getFirst();
        t.db.update("""
            INSERT INTO claim_request(request_id,campaign_id,user_id,campus_id,state,reason,accepted_at,trace_id,epoch,
                created_at,updated_at) VALUES(?,?,1,1,'RECONCILING','RETRY_EXHAUSTED',?,'t',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
            """, request, id, Campaigns.db(Instant.ofEpochMilli(e.acceptedAt())));
        assertEquals("RETRY_EXHAUSTED", anomalies.list(id).getFirst().category());
        assertEquals("SUCCEEDED", anomalies.act(3, new Anomalies.Action(null, request, "RETRY", "数据库已恢复"), "a").after());
        assertEquals(ClaimWorker.Result.REUSED, worker.applyWithRetry(e), "the original message arriving later is harmless");
        assertEquals(1, t.count("SELECT COUNT(*) FROM voucher WHERE campaign_id=?", id));
    }

    /**
     * Duplicate compensation runs: two compensator instances (the scheduled job of two marketing
     * instances) plus administrators pressing "retry" race over the same PENDING rows from many threads.
     * Every place must come back to Redis exactly once and every row must end DONE.
     */
    @Test
    void duplicateCompensationRunsReturnEachPlaceExactlyOnce() throws Exception {
        long id = ID + 5;
        campaign(id, 40);
        List<String> failed = new ArrayList<>();
        for (long user = 1; user <= 30; user++) failed.add(claim(id, user, "comp-key-" + user));
        assertEquals(10L, res.stock(id));
        for (int i = 0; i < failed.size(); i++) {
            t.db.update("""
                INSERT INTO claim_request(request_id,campaign_id,user_id,campus_id,state,reason,accepted_at,trace_id,epoch,
                    created_at,updated_at) VALUES(?,?,?,1,'FAILED','OUTSIDE_WINDOW',UTC_TIMESTAMP(3),'t',1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, failed.get(i), id, i + 1);
            t.db.update("""
                INSERT INTO claim_compensation(request_id,campaign_id,user_id,state,reason,created_at,updated_at)
                VALUES(?,?,?,'PENDING','OUTSIDE_WINDOW',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, failed.get(i), id, i + 1);
        }
        var first = new Compensator(t.db, t.tx, res, true);
        var second = new Compensator(t.db, t.tx, res, true);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(12);
        var start = new java.util.concurrent.CountDownLatch(1);
        var retries = new java.util.concurrent.atomic.AtomicInteger();
        List<java.util.concurrent.Future<?>> jobs = new ArrayList<>();
        try {
            for (int n = 0; n < 8; n++) {
                Compensator c = n % 2 == 0 ? first : second;
                jobs.add(pool.submit(() -> { start.await(); c.run(); return null; }));
            }
            for (int n = 0; n < 4; n++) {
                int offset = n;
                jobs.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < failed.size(); i++) {
                        String request = failed.get((i + offset * 7) % failed.size());
                        try {
                            anomalies.act(9, new Anomalies.Action(null, request, "RETRY", "并发重试测试"), "t" + offset);
                            retries.incrementAndGet();
                        } catch (ResponseStatusException alreadyHandled) {
                            // DONE or locked elsewhere: refused without changing anything
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var job : jobs) job.get(60, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        first.run();
        assertEquals(40L, res.stock(id), "30 places returned exactly once");
        assertEquals(0, res.holders(id).size());
        assertEquals(30, t.count("SELECT COUNT(*) FROM claim_compensation WHERE campaign_id=? AND state='DONE'", id));
        assertEquals(0, t.count("SELECT COUNT(*) FROM claim_compensation WHERE campaign_id=? AND state<>'DONE'", id));
        var report = reconciler.reconcile(id);
        assertTrue(report.problems().stream().noneMatch(p -> "BLOCKING".equals(p.severity()) || "ERROR".equals(p.severity())),
                report.problems().toString());
    }
}
