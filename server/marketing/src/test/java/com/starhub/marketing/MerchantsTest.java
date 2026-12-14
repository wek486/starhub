package com.starhub.marketing;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Redemption transaction against the real schema (infra/marketing.sql) in H2's MySQL mode: shop
 * permission, idempotency, conditional state change, concurrency, rollback when the record fails,
 * expiry with the database clock and the student-side code reveal.
 */
class MerchantsTest {
    private TestDb t;
    private Merchants merchants;
    private static final long C1 = 8001, C2 = 8002;
    private static final String CODE = "ABCDEFGH2345", OTHER_SHOP = "ZZZZZZZZ9999", OLD = "QQQQQQQQ7777";
    private static final long STAFF1 = 3, STAFF2 = 2, STUDENT = 1;

    @BeforeEach
    void setUp() throws Exception {
        t = new TestDb();
        Instant now = Instant.now();
        // Campaign 1 already ended: its vouchers stay redeemable until they expire.
        t.campaign(C1, 1, 10, 7, now.minusSeconds(7200), now.minusSeconds(60), now.plusSeconds(86400));
        t.campaign(C2, 2, 10, 9, now.minusSeconds(60), now.plusSeconds(3600), now.plusSeconds(86400));
        t.voucher(901, C1, 11, CODE, now.plusSeconds(86400));
        t.voucher(902, C2, 12, OTHER_SHOP, now.plusSeconds(86400));
        t.voucher(903, C1, 13, OLD, now.minusSeconds(1));
        merchants = new Merchants(t.db, t.tx, Faults.none());
    }

    @AfterEach
    void tearDown() throws Exception {
        t.close();
    }

    private Merchants.Result redeem(Merchants m, long staff, long shop, String code, String key) {
        return m.redeem(staff, new Merchants.Form(shop, code), key, "trace-" + key);
    }

    @Test
    void redeemsOnceAndTheSameKeyReplaysTheOriginal() {
        var first = redeem(merchants, STAFF1, 1, "abcd-efgh 2345", "redeem-key-0001");
        assertEquals(HttpStatus.OK, first.status());
        assertFalse(first.redemption().replayed());
        assertEquals("AB••••••••45", first.redemption().code(), "the full code is never echoed");
        assertEquals("REDEEMED", t.db.queryForObject("SELECT state FROM voucher WHERE id=901", String.class));
        var again = redeem(merchants, STAFF1, 1, CODE, "redeem-key-0001");
        assertEquals(HttpStatus.OK, again.status());
        assertTrue(again.redemption().replayed());
        assertEquals(first.redemption().redemptionId(), again.redemption().redemptionId());
        var reused = redeem(merchants, STAFF1, 1, OLD, "redeem-key-0001");
        assertEquals(HttpStatus.CONFLICT, reused.status());
        assertEquals("KEY_REUSED", reused.reason());
        var second = redeem(merchants, STAFF1, 1, CODE, "redeem-key-0002");
        assertEquals(HttpStatus.CONFLICT, second.status());
        assertEquals("ALREADY_REDEEMED", second.reason());
        assertEquals("REDEEMED", second.voucher().status());
        assertEquals(1, t.count("SELECT COUNT(*) FROM voucher_redemption WHERE voucher_id=901"));
        assertEquals(7, t.count("SELECT remaining FROM campaign WHERE id=?", C1), "redemption never returns stock");
        assertEquals("ALREADY_REDEEMED", redeem(merchants, STAFF1, 1, CODE, "redeem-key-0002").reason(),
                "a stored refusal replays too");
    }

    @Test
    void otherShopsAndNonStaffCannotRedeem() {
        var ex = assertThrows(ResponseStatusException.class, () -> redeem(merchants, STUDENT, 1, CODE, "redeem-key-0003"));
        assertEquals(403, ex.getStatusCode().value());
        ex = assertThrows(ResponseStatusException.class, () -> redeem(merchants, STAFF2, 1, CODE, "redeem-key-0004"));
        assertEquals(403, ex.getStatusCode().value(), "staff of shop 2 has no rights in shop 1");
        var foreign = redeem(merchants, STAFF2, 2, CODE, "redeem-key-0005");
        assertEquals(HttpStatus.NOT_FOUND, foreign.status(), "another shop's code looks unknown");
        assertNull(foreign.voucher());
        assertEquals(HttpStatus.NOT_FOUND, redeem(merchants, STAFF1, 1, "HHHHHHHHHHHH", "redeem-key-0006").status());
        assertEquals("INVALID_CODE", redeem(merchants, STAFF1, 1, "abc", "redeem-key-0007").reason());
        assertEquals("INVALID_KEY", redeem(merchants, STAFF1, 1, CODE, "short").reason());
        assertEquals("ISSUED", t.db.queryForObject("SELECT state FROM voucher WHERE id=901", String.class));
        assertThrows(ResponseStatusException.class, () -> merchants.me(STUDENT));
        assertEquals("1", merchants.me(STAFF1).shops().getFirst().shopId());
    }

    @Test
    void disabledMemberLosesRightsImmediately() {
        t.db.update("UPDATE shop_member SET state='DISABLED' WHERE user_id=?", STAFF1);
        assertThrows(ResponseStatusException.class, () -> redeem(merchants, STAFF1, 1, CODE, "redeem-key-0008"));
    }

    @Test
    void expiredVoucherIsRefusedWithTheDatabaseClock() {
        var expired = redeem(merchants, STAFF1, 1, OLD, "redeem-key-0009");
        assertEquals(HttpStatus.CONFLICT, expired.status());
        assertEquals("EXPIRED", expired.reason());
        assertEquals("ISSUED", t.db.queryForObject("SELECT state FROM voucher WHERE id=903", String.class));
        assertEquals("EXPIRED", merchants.preview(STAFF1, new Merchants.Form(1L, OLD)).status());
        assertEquals("AVAILABLE", merchants.preview(STAFF1, new Merchants.Form(1L, CODE)).status());
    }

    @Test
    void recordFailureRollsTheVoucherBack() {
        var failing = new Merchants(t.db, t.tx, new Faults(0, 0, 0, 0, 0, true));
        assertThrows(RuntimeException.class, () -> redeem(failing, STAFF1, 1, CODE, "redeem-key-0010"));
        assertEquals("ISSUED", t.db.queryForObject("SELECT state FROM voucher WHERE id=901", String.class));
        assertNull(t.db.queryForObject("SELECT redeemed_at FROM voucher WHERE id=901", java.time.LocalDateTime.class));
        assertEquals(0, t.count("SELECT COUNT(*) FROM voucher_redemption"));
        assertEquals(0, t.count("SELECT COUNT(*) FROM redeem_key"), "the key is not burnt by a failed attempt");
        assertEquals(HttpStatus.OK, redeem(merchants, STAFF1, 1, CODE, "redeem-key-0010").status());
    }

    @Test
    void hundredStaffRacingForOneVoucherChangeItOnce() throws Exception {
        for (long staff = 100; staff < 200; staff++) {
            t.db.update("""
                INSERT INTO shop_member(shop_id,user_id,role,state,created_at,updated_at)
                VALUES(1,?,'STAFF','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, staff);
        }
        var pool = Executors.newFixedThreadPool(16);
        var start = new CountDownLatch(1);
        List<Future<Merchants.Result>> runs = new ArrayList<>();
        for (long staff = 100; staff < 200; staff++) {
            long s = staff;
            runs.add(pool.submit(() -> {
                start.await();
                return redeem(merchants, s, 1, CODE, "race-key-" + s);
            }));
        }
        start.countDown();
        Map<String, Integer> outcome = new TreeMap<>();
        for (var r : runs) {
            var result = r.get(60, TimeUnit.SECONDS);
            outcome.merge(result.reason() == null ? "OK" : result.reason(), 1, Integer::sum);
        }
        pool.shutdown();
        assertEquals(Map.of("OK", 1, "ALREADY_REDEEMED", 99), outcome);
        assertEquals(1, t.count("SELECT COUNT(*) FROM voucher_redemption WHERE voucher_id=901"));
    }

    @Test
    void historyIsPerShopAndMasked() {
        redeem(merchants, STAFF1, 1, CODE, "redeem-key-0011");
        var rows = merchants.history(STAFF1, 1L, 10);
        assertEquals(1, rows.size());
        assertFalse(rows.getFirst().code().contains("CDEF"));
        assertNotNull(rows.getFirst().redeemedAtLocal());
        assertTrue(merchants.history(STAFF2, 2L, 10).isEmpty());
        assertThrows(ResponseStatusException.class, () -> merchants.history(STAFF2, 1L, 10));
    }

    @Test
    void timesAreShownInTheShopTimezone() {
        assertEquals("2026-01-01 08:00:00", Merchants.local(Instant.parse("2026-01-01T00:00:00Z"), "Asia/Shanghai"));
        assertEquals("2026-01-01 00:00:00 UTC", Merchants.local(Instant.parse("2026-01-01T00:00:00Z"), "Not/AZone"));
        assertNull(Merchants.normalize("ABCDEFGH234I"), "I is not in the alphabet");
        assertEquals(CODE, Merchants.normalize(" abcd-efgh-2345 "));
    }

    @Test
    void studentListsAreMaskedAndOnlyTheOwnerCanRevealAUsableCode() {
        var campaigns = new Campaigns(t.db, t.tx, null, null, false);
        var claims = new ClaimService(t.db, campaigns, null, null);
        var list = claims.vouchers(11);
        assertEquals(1, list.size());
        assertEquals("AB••••••••45", list.getFirst().code());
        assertEquals("AVAILABLE", list.getFirst().status());
        assertEquals("1", list.getFirst().shopId());
        assertEquals("Asia/Shanghai", list.getFirst().timezone());
        assertEquals(CODE, claims.code(11, 901).code());
        var other = assertThrows(ResponseStatusException.class, () -> claims.code(12, 901));
        assertEquals(404, other.getStatusCode().value());
        assertEquals("EXPIRED", claims.vouchers(13).getFirst().status());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> claims.code(13, 903)).getStatusCode().value());
        redeem(merchants, STAFF1, 1, CODE, "redeem-key-0012");
        assertEquals("REDEEMED", claims.vouchers(11).getFirst().status());
        assertNotNull(claims.vouchers(11).getFirst().redeemedAt());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> claims.code(11, 901)).getStatusCode().value());
    }
}
