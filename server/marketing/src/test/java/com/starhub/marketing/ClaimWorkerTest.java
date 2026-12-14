package com.starhub.marketing;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Consumer transaction against the real schema file (infra/marketing.sql) in H2's MySQL mode:
 * conditional stock decrement, unique constraints, duplicate delivery and failure records.
 */
class ClaimWorkerTest {
    private JdbcTemplate db;
    private ClaimWorker worker;
    private java.sql.Connection keeper;
    private final JsonMapper json = JsonMapper.builder().build();
    private static final long CAMPAIGN = 7001;

    @BeforeEach
    void schema() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:mkt" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;LOCK_TIMEOUT=20000;DB_CLOSE_DELAY=-1");
        // H2 binds CHECK constraints to the session that created them: keep that session open.
        keeper = source.getConnection();
        var ddl = new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(keeper, true));
        ddl.execute("CREATE ALIAS UTC_TIMESTAMP FOR 'com.starhub.marketing.H2Clock.utc'");
        String sql = Files.readString(Path.of("../../infra/marketing.sql"));
        for (String statement : sql.replaceAll("(?m)^--.*$", "").split(";")) {
            String s = statement.strip();
            if (s.isEmpty() || s.startsWith("CREATE DATABASE") || s.startsWith("USE ")) continue;
            ddl.execute(s);
        }
        db = new JdbcTemplate(source);
        campaign(CAMPAIGN, 100, Instant.now().minusSeconds(60), Instant.now().plusSeconds(3600));
        var env = new StandardEnvironment();
        worker = new ClaimWorker(db, new DataSourceTransactionManager(source), json, env,
                new ClaimQueue(env, false), false);
    }

    @AfterEach
    void close() throws Exception {
        keeper.close();
    }

    private void campaign(long id, int total, Instant start, Instant end) {
        db.update("""
            INSERT INTO campaign(id,shop_id,campus_id,title,description,start_at,end_at,voucher_expires_at,total,remaining,
                state,version,warmed_at,created_by,updated_by,created_at,updated_at)
            VALUES(?,1,1,'测试券','',?,?,?,?,?,'LIVE',1,UTC_TIMESTAMP(3),1,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
            """, id, Campaigns.db(start), Campaigns.db(end), Campaigns.db(end.plusSeconds(86400)), total, total);
    }

    private static StreamRelay.ClaimEvent event(long campaign, long user, long campus, Instant accepted) {
        String request = Reservations.newRequestId(campaign);
        return new StreamRelay.ClaimEvent(request, ClaimQueue.TYPE, 1, request, campaign, user, campus,
                accepted.toEpochMilli(), "trace-" + user, "0-1", 0);
    }

    private long count(String sql, Object... args) {
        return db.queryForObject(sql, Long.class, args);
    }

    @Test
    void databaseNeverOversellsEvenWhenMoreEventsArriveThanStock() throws Exception {
        var pool = Executors.newFixedThreadPool(8);
        List<Future<ClaimWorker.Result>> results = new ArrayList<>();
        for (long user = 1; user <= 150; user++) {
            var e = event(CAMPAIGN, user, 1, Instant.now());
            results.add(pool.submit(() -> worker.applyWithRetry(e)));
        }
        Map<ClaimWorker.Result, Integer> outcome = new EnumMap<>(ClaimWorker.Result.class);
        for (var r : results) outcome.merge(r.get(), 1, Integer::sum);
        pool.shutdown();
        assertEquals(100, outcome.get(ClaimWorker.Result.SUCCEEDED));
        assertEquals(50, outcome.get(ClaimWorker.Result.FAILED));
        assertEquals(100, count("SELECT COUNT(*) FROM voucher WHERE campaign_id=?", CAMPAIGN));
        assertEquals(100, count("SELECT COUNT(DISTINCT user_id) FROM voucher WHERE campaign_id=?", CAMPAIGN));
        assertEquals(0, count("SELECT remaining FROM campaign WHERE id=?", CAMPAIGN));
        assertEquals(50, count("SELECT COUNT(*) FROM claim_compensation WHERE state='VERIFY' AND reason='SOLD_OUT'"),
                "Redis/MySQL disagreement is never returned blindly");
        assertEquals(0, count("SELECT COUNT(*) FROM claim_request WHERE state='PROCESSING'"));
    }

    @Test
    void duplicateDeliveryIssuesOnce() throws Exception {
        var e = event(CAMPAIGN, 5, 1, Instant.now());
        var pool = Executors.newFixedThreadPool(6);
        List<Future<ClaimWorker.Result>> results = new ArrayList<>();
        for (int i = 0; i < 6; i++) results.add(pool.submit(() -> worker.applyWithRetry(e)));
        int succeeded = 0;
        for (var r : results) if (r.get() == ClaimWorker.Result.SUCCEEDED) succeeded++;
        pool.shutdown();
        assertEquals(1, succeeded);
        assertEquals(ClaimWorker.Result.REUSED, worker.applyWithRetry(e), "late redelivery reuses the result");
        assertEquals(1, count("SELECT COUNT(*) FROM voucher WHERE request_id=?", e.requestId()));
        assertEquals(99, count("SELECT remaining FROM campaign WHERE id=?", CAMPAIGN));
        assertEquals(1, count("SELECT COUNT(*) FROM campaign_event WHERE request_id=? AND type='CLAIM_SUCCEEDED'",
                e.requestId()));
    }

    @Test
    void oneVoucherPerUserAcrossRequests() throws Exception {
        assertEquals(ClaimWorker.Result.SUCCEEDED, worker.applyWithRetry(event(CAMPAIGN, 8, 1, Instant.now())));
        var second = event(CAMPAIGN, 8, 1, Instant.now());
        assertEquals(ClaimWorker.Result.FAILED, worker.applyWithRetry(second));
        assertEquals("ALREADY_HOLDER", db.queryForObject("SELECT reason FROM claim_request WHERE request_id=?",
                String.class, second.requestId()));
        assertEquals(99, count("SELECT remaining FROM campaign WHERE id=?", CAMPAIGN));
    }

    @Test
    void windowAndCampusAreCheckedWithAcceptanceTime() throws Exception {
        var early = event(CAMPAIGN, 11, 1, Instant.now().minusSeconds(3600));
        var foreign = event(CAMPAIGN, 12, 2, Instant.now());
        assertEquals(ClaimWorker.Result.FAILED, worker.applyWithRetry(early));
        assertEquals(ClaimWorker.Result.FAILED, worker.applyWithRetry(foreign));
        assertEquals("PENDING", db.queryForObject("SELECT state FROM claim_compensation WHERE request_id=?",
                String.class, early.requestId()));
        assertEquals(100, count("SELECT remaining FROM campaign WHERE id=?", CAMPAIGN));
        assertEquals(ClaimWorker.Result.REUSED, worker.applyWithRetry(early), "a failed request never issues later");
        assertEquals(0, count("SELECT COUNT(*) FROM voucher"));
    }

    @Test
    void forgedOwnerOrMalformedEventIsRejected() throws Exception {
        var e = event(CAMPAIGN, 20, 1, Instant.now());
        worker.applyWithRetry(e);
        var forged = new StreamRelay.ClaimEvent(e.requestId(), e.type(), 1, e.requestId(), CAMPAIGN, 21, 1,
                e.acceptedAt(), "x", "0-2", 0);
        assertThrows(IllegalArgumentException.class, () -> worker.applyWithRetry(forged));
        assertThrows(IllegalArgumentException.class, () -> worker.handle("{not json".getBytes()));
        var wrongCampaign = new StreamRelay.ClaimEvent(e.requestId(), e.type(), 1, e.requestId(), 9, 20, 1,
                e.acceptedAt(), "x", "0-2", 0);
        assertThrows(IllegalArgumentException.class, () -> worker.handle(json.writeValueAsBytes(wrongCampaign)));
        assertEquals(1, count("SELECT COUNT(*) FROM voucher"));
    }

    private static StreamRelay.ClaimEvent withEpoch(StreamRelay.ClaimEvent e, int epoch) {
        return new StreamRelay.ClaimEvent(e.eventId(), e.type(), 2, e.requestId(), e.campaignId(), e.userId(),
                e.campusId(), e.acceptedAt(), e.traceId(), e.streamId(), epoch);
    }

    @Test
    void eventFromBeforeARebuildIsParkedAndNeverIssued() throws Exception {
        db.update("UPDATE campaign SET epoch=2 WHERE id=?", CAMPAIGN);
        var late = withEpoch(event(CAMPAIGN, 30, 1, Instant.now()), 1);
        assertEquals(ClaimWorker.Result.RECONCILING, worker.applyWithRetry(late));
        assertEquals("RECONCILING", db.queryForObject("SELECT state FROM claim_request WHERE request_id=?",
                String.class, late.requestId()));
        assertEquals("STALE_EPOCH", db.queryForObject("SELECT reason FROM claim_request WHERE request_id=?",
                String.class, late.requestId()));
        assertEquals(100, count("SELECT remaining FROM campaign WHERE id=?", CAMPAIGN), "no stock taken");
        assertEquals(0, count("SELECT COUNT(*) FROM voucher"));
        assertEquals(ClaimWorker.Result.REUSED, worker.applyWithRetry(late), "a duplicate delivery changes nothing");
        assertEquals(1, count("SELECT COUNT(*) FROM campaign_event WHERE request_id=? AND type='CLAIM_STALE'",
                late.requestId()));
        var current = withEpoch(event(CAMPAIGN, 31, 1, Instant.now()), 2);
        assertEquals(ClaimWorker.Result.SUCCEEDED, worker.applyWithRetry(current));
        assertEquals(2, count("SELECT epoch FROM claim_request WHERE request_id=?", current.requestId()));
        var legacy = event(CAMPAIGN, 32, 1, Instant.now());
        assertEquals(ClaimWorker.Result.RECONCILING, worker.applyWithRetry(legacy),
                "a V0.7 entry without epoch belongs to generation 1");
    }

    @Test
    void duplicateDeliveriesUnderConcurrencyIssueOnce() throws Exception {
        var e = event(CAMPAIGN, 40, 1, Instant.now());
        var pool = Executors.newFixedThreadPool(8);
        List<Future<ClaimWorker.Result>> runs = new ArrayList<>();
        for (int i = 0; i < 20; i++) runs.add(pool.submit(() -> worker.applyWithRetry(e)));
        int succeeded = 0;
        for (var r : runs) if (r.get() == ClaimWorker.Result.SUCCEEDED) succeeded++;
        pool.shutdown();
        assertEquals(1, succeeded);
        assertEquals(1, count("SELECT COUNT(*) FROM voucher WHERE request_id=?", e.requestId()));
        assertEquals(99, count("SELECT remaining FROM campaign WHERE id=?", CAMPAIGN));
    }

    @Test
    void rejectRules() {
        var now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var w = new ClaimWorker.Window(1, "LIVE", now.minusSeconds(10), now.plusSeconds(10), now.plusSeconds(99));
        assertNull(ClaimWorker.reject(w, event(1, 1, 1, now)));
        assertEquals("OUTSIDE_WINDOW", ClaimWorker.reject(w, event(1, 1, 1, now.plusSeconds(10))), "end is exclusive");
        assertNull(ClaimWorker.reject(w, event(1, 1, 1, now.minusSeconds(10))), "start is inclusive");
        assertEquals("CAMPUS_MISMATCH", ClaimWorker.reject(w, event(1, 1, 2, now)));
        assertEquals("CAMPAIGN_UNAVAILABLE", ClaimWorker.reject(null, event(1, 1, 1, now)));
        assertEquals(12, ClaimWorker.code().length());
        assertTrue(Merchants.CODE.matcher(ClaimWorker.code()).matches(), "codes use the unambiguous alphabet");
    }
}
