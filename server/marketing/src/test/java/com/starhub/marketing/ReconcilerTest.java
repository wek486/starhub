package com.starhub.marketing;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Pure reconciliation arithmetic: every unit of difference is explained by a request, deduplicated. */
class ReconcilerTest {
    private static final Instant NOW = Instant.parse("2026-12-13T10:00:00Z");
    private static final long GRACE = 120_000;

    private static Campaigns.Campaign campaign(int total, int remaining, int epoch) {
        return new Campaigns.Campaign(1, 1, "店", 1, "Asia/Shanghai", "t", "", NOW.minusSeconds(3600), NOW.plusSeconds(3600),
                NOW.plusSeconds(86400), total, remaining, "LIVE", null, 2, NOW.minusSeconds(4000), epoch);
    }

    private static Reconciler.DbFacts db(Map<Long, String> vouchers, Map<String, Reconciler.DbClaim> claims) {
        return new Reconciler.DbFacts(vouchers.size(), 0, 0, vouchers.size(), 0, 0, 0, vouchers.size(), vouchers, claims,
                Map.of(), Map.of());
    }

    private static Reservations.Pending processing(long user, Instant at) {
        return new Reservations.Pending("PROCESSING", user, at.toEpochMilli());
    }

    private static Reconciler.RedisFacts redis(long stock, Map<Long, String> holders, Map<String, Reservations.Pending> reqs,
                                               long released, int epoch) {
        return new Reconciler.RedisFacts(true, true, false, stock, epoch, "0", released, holders, reqs);
    }

    private static Reconciler.Pipeline idle(Set<String> stream, long ready) {
        return new Reconciler.Pipeline(true, stream.size(), 0, stream.size(), stream,
                new ClaimQueue.QueueStats(ready, null, 1, "AMQP"), 0, true);
    }

    private static Set<String> codes(Reconciler.Report r) {
        Set<String> out = new TreeSet<>();
        r.problems().forEach(p -> out.add(p.code()));
        return out;
    }

    @Test
    void settledAndYoungInFlightRequestsExplainTheDifference() {
        var vouchers = Map.of(1L, "1.a", 2L, "1.b", 3L, "1.c");
        var claims = new HashMap<String, Reconciler.DbClaim>();
        vouchers.forEach((u, r) -> claims.put(r, new Reconciler.DbClaim(r, u, "SUCCEEDED", null, null, NOW)));
        var holders = new HashMap<>(vouchers);
        holders.put(4L, "1.d");
        var report = Reconciler.analyze(campaign(10, 7, 1), db(vouchers, claims),
                redis(6, holders, Map.of("1.d", processing(4, NOW.minusSeconds(5))), 0, 1), idle(Set.of(), 0), NOW, GRACE);
        assertTrue(report.ok(), report.problems().toString());
        assertEquals(3L, report.requests().get("SETTLED"));
        assertEquals(1L, report.requests().get("IN_FLIGHT"));
        assertEquals(1L, report.difference().get("mysqlRemainingMinusRedisStock"));
        assertEquals(0L, report.difference().get("unexplained"));
    }

    @Test
    void oldRequestNowhereInThePipelineIsAnOrphanButOnlyThen() {
        var holders = Map.of(5L, "1.e");
        var reqs = Map.of("1.e", processing(5, NOW.minusSeconds(600)));
        var orphan = Reconciler.analyze(campaign(10, 10, 1), db(Map.of(), Map.of()), redis(9, holders, reqs, 0, 1),
                idle(Set.of(), 0), NOW, GRACE);
        assertEquals(1L, orphan.requests().get("ORPHAN"));
        assertTrue(codes(orphan).contains("ORPHAN"));
        assertFalse(orphan.ok());
        assertEquals(0L, orphan.difference().get("unexplained"));
        var inStream = Reconciler.analyze(campaign(10, 10, 1), db(Map.of(), Map.of()), redis(9, holders, reqs, 0, 1),
                idle(Set.of("1.e"), 0), NOW, GRACE);
        assertEquals(1L, inStream.requests().get("IN_FLIGHT"), "still in the Stream");
        var queued = Reconciler.analyze(campaign(10, 10, 1), db(Map.of(), Map.of()), redis(9, holders, reqs, 0, 1),
                idle(Set.of(), 3), NOW, GRACE);
        assertEquals(1L, queued.requests().get("IN_FLIGHT"), "RabbitMQ may still hold it");
        var unknownWorkers = Reconciler.analyze(campaign(10, 10, 1), db(Map.of(), Map.of()), redis(9, holders, reqs, 0, 1),
                new Reconciler.Pipeline(true, 0, 0, 0, Set.of(), new ClaimQueue.QueueStats(0, null, 1, "AMQP"), 0, false),
                NOW, GRACE);
        assertEquals(1L, unknownWorkers.requests().get("IN_FLIGHT"), "unknown unacked count is never 'lost'");
    }

    @Test
    void aRequestInBothStreamAndQueueIsCountedOnce() {
        var holders = Map.of(6L, "1.f");
        var report = Reconciler.analyze(campaign(10, 10, 1), db(Map.of(), Map.of()),
                redis(9, holders, Map.of("1.f", processing(6, NOW.minusSeconds(1))), 0, 1),
                new Reconciler.Pipeline(true, 1, 1, 0, Set.of("1.f"), new ClaimQueue.QueueStats(1, 1L, 1, "AMQP+MANAGEMENT_API"),
                        1, true), NOW, GRACE);
        assertEquals(1L, report.requests().get("IN_FLIGHT"));
        assertEquals(1L, report.difference().get("mysqlRemainingMinusRedisStock"));
        assertTrue(report.ok());
    }

    @Test
    void failuresWaitingForCompensationVerificationOrClosureAreNamed() {
        var claims = Map.of(
                "1.g", new Reconciler.DbClaim("1.g", 7, "FAILED", "OUTSIDE_WINDOW", "PENDING", NOW),
                "1.h", new Reconciler.DbClaim("1.h", 8, "FAILED", "SOLD_OUT", "VERIFY", NOW),
                "1.i", new Reconciler.DbClaim("1.i", 9, "RECONCILING", "RETRY_EXHAUSTED", null, NOW));
        var holders = Map.of(7L, "1.g", 8L, "1.h", 9L, "1.i");
        var report = Reconciler.analyze(campaign(10, 10, 1), db(Map.of(), claims), redis(6, holders, Map.of(), 1, 1),
                idle(Set.of(), 0), NOW, GRACE);
        assertEquals(1L, report.requests().get("PENDING_COMPENSATION"));
        assertEquals(1L, report.requests().get("NEEDS_VERIFY"));
        assertEquals(1L, report.requests().get("RECONCILING"));
        assertEquals(1L, report.difference().get("releasedWithoutReturn"));
        assertEquals(0L, report.difference().get("unexplained"));
        assertTrue(report.ok(), "warnings only");
        assertTrue(codes(report).containsAll(Set.of("NEEDS_VERIFY", "RECONCILING")));
    }

    @Test
    void lostKeysOverstatedStockEpochAndMissingHoldersBlockResume() {
        var missing = Reconciler.analyze(campaign(10, 10, 1), db(Map.of(), Map.of()),
                new Reconciler.RedisFacts(false, false, false, null, null, null, 0, Map.of(), Map.of()), idle(Set.of(), 0),
                NOW, GRACE);
        assertTrue(missing.blocking());
        assertTrue(codes(missing).contains("REDIS_KEYS_MISSING"));

        var vouchers = Map.of(1L, "1.a");
        var claims = Map.of("1.a", new Reconciler.DbClaim("1.a", 1, "SUCCEEDED", null, null, NOW));
        var dbOnly = Reconciler.analyze(campaign(10, 9, 1), db(vouchers, claims), redis(10, Map.of(), Map.of(), 0, 1),
                idle(Set.of(), 0), NOW, GRACE);
        assertTrue(codes(dbOnly).containsAll(Set.of("DB_ONLY_HOLDER", "REDIS_OVERSTATED")));
        assertTrue(dbOnly.blocking());

        var epoch = Reconciler.analyze(campaign(10, 10, 2), db(Map.of(), Map.of()), redis(10, Map.of(), Map.of(), 0, 1),
                idle(Set.of(), 0), NOW, GRACE);
        assertTrue(codes(epoch).contains("EPOCH_MISMATCH"));
        assertTrue(epoch.blocking());
    }

    @Test
    void ledgerAndRedemptionMismatchesAreErrors() {
        var vouchers = Map.of(1L, "1.a");
        var claims = Map.of("1.a", new Reconciler.DbClaim("1.a", 1, "SUCCEEDED", null, null, NOW));
        var facts = new Reconciler.DbFacts(1, 1, 0, 0, 0, 1, 0, 1, vouchers, claims, Map.of(), Map.of());
        var report = Reconciler.analyze(campaign(10, 8, 1), facts, redis(9, vouchers, Map.of(), 0, 1),
                idle(Set.of(), 0), NOW, GRACE);
        assertTrue(codes(report).containsAll(Set.of("DB_BALANCE", "REDEMPTION_MISMATCH")));
        assertFalse(report.ok());
    }
}
