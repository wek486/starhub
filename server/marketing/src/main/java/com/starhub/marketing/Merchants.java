package com.starhub.marketing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * Minimum merchant redemption (V0.8). Staff are normal StarHub accounts; an ACTIVE shop_member row
 * grants rights for that one shop. A redemption is one MySQL transaction:
 * <ol>
 * <li>membership of the staff member in the requested shop;</li>
 * <li>idempotency row (staff, sha256(Idempotency-Key)) inserted and locked: the same key with other
 *     content is refused (KEY_REUSED), the same key with the same content replays the stored outcome;</li>
 * <li>voucher row locked by code; a code of another shop answers exactly like an unknown code;</li>
 * <li>state and expiry checked with the database clock, then the conditional update
 *     ISSUED → REDEEMED (… AND state='ISSUED' AND expires_at &gt; now);</li>
 * <li>redemption row, unique per voucher_id. If it cannot be written the whole transaction, including
 *     the voucher state, rolls back.</li>
 * </ol>
 * Redemption does not depend on the campaign window: a voucher that is still valid can be redeemed
 * after the campaign ended. Neither redemption nor expiry gives stock back.
 */
@Service
public class Merchants {
    private static final Logger log = LoggerFactory.getLogger(Merchants.class);
    static final Pattern CODE = Pattern.compile("[A-HJ-NP-Z2-9]{12}");
    static final Pattern KEY = Pattern.compile("[!-~]{8,128}");
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Faults faults;

    Merchants(JdbcTemplate db, PlatformTransactionManager manager, Faults faults) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.faults = faults;
    }

    public record Shop(String shopId, String shopName, String timezone, String role) {}

    public record Me(String userId, List<Shop> shops) {}

    public record Form(Long shopId, String code) {}

    public record Preview(String voucherId, String campaignTitle, String shopName, String code, String status,
                          Instant expiresAt, String expiresAtLocal, Instant redeemedAt, String redeemedAtLocal,
                          String timezone) {}

    public record Redemption(String redemptionId, String voucherId, String campaignTitle, String shopId, String shopName,
                             String code, String staffUserId, Instant redeemedAt, String redeemedAtLocal, String timezone,
                             boolean replayed) {}

    /** status 200 with a redemption, or a refusal with a stable reason code. */
    public record Result(HttpStatus status, String message, String reason, Redemption redemption, Preview voucher) {}

    static String normalize(String code) {
        if (code == null) return null;
        String value = code.strip().toUpperCase(Locale.ROOT).replaceAll("[\\s-]", "");
        return CODE.matcher(value).matches() ? value : null;
    }

    static String local(Instant instant, String zone) {
        if (instant == null) return null;
        try {
            return LOCAL.format(instant.atZone(ZoneId.of(zone)));
        } catch (DateTimeException invalidZone) {
            return LOCAL.format(instant.atZone(ZoneOffset.UTC)) + " UTC";
        }
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    List<Shop> shops(long user) {
        return db.query("""
            SELECT m.shop_id,s.name,s.timezone,m.role FROM shop_member m JOIN shop s ON s.id=m.shop_id
            WHERE m.user_id=? AND m.state='ACTIVE' AND s.state='ACTIVE' ORDER BY m.shop_id
            """, (rs, n) -> new Shop(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)), user);
    }

    Me me(long user) {
        List<Shop> shops = shops(user);
        if (shops.isEmpty()) throw new ResponseStatusException(FORBIDDEN, "当前账号不是任何门店的店员");
        return new Me(Long.toString(user), shops);
    }

    /** The staff member's shop, or 403. Shop ids the user does not belong to are not distinguished. */
    Shop member(long user, Long shopId) {
        if (shopId == null) throw new ResponseStatusException(BAD_REQUEST, "请选择门店");
        return shops(user).stream().filter(s -> s.shopId().equals(Long.toString(shopId))).findFirst()
                .orElseThrow(() -> new ResponseStatusException(FORBIDDEN, "没有该门店的核销权限"));
    }

    private record VoucherRow(long id, long campaignId, long shopId, String code, String state, boolean valid,
                              Instant expiresAt, Instant redeemedAt, String title) {}

    private Optional<VoucherRow> voucher(String code, boolean lock) {
        // Lock only the voucher row: the campaign row is the claim workers' hot row.
        var rows = db.query("""
            SELECT id,campaign_id,code,state,expires_at>UTC_TIMESTAMP(3) AS valid,expires_at,redeemed_at FROM voucher
            WHERE code=?""" + (lock ? " FOR UPDATE" : ""), (rs, n) -> new Object[]{rs.getLong(1), rs.getLong(2),
                rs.getString(3), rs.getString(4), rs.getBoolean(5), Campaigns.utc(rs, "expires_at"),
                Campaigns.utc(rs, "redeemed_at")}, code);
        if (rows.isEmpty()) return Optional.empty();
        Object[] v = rows.getFirst();
        long campaign = (Long) v[1];
        var owner = db.query("SELECT shop_id,title FROM campaign WHERE id=?",
                (rs, n) -> new Object[]{rs.getLong(1), rs.getString(2)}, campaign);
        if (owner.isEmpty()) return Optional.empty();
        return Optional.of(new VoucherRow((Long) v[0], campaign, (Long) owner.getFirst()[0], (String) v[2], (String) v[3],
                (Boolean) v[4], (Instant) v[5], (Instant) v[6], (String) owner.getFirst()[1]));
    }

    private static String status(VoucherRow v) {
        return "REDEEMED".equals(v.state()) ? "REDEEMED" : v.valid() ? "AVAILABLE" : "EXPIRED";
    }

    private static Preview preview(VoucherRow v, Shop shop) {
        return new Preview(Long.toString(v.id()), v.title(), shop.shopName(), ClaimService.mask(v.code()), status(v),
                v.expiresAt(), local(v.expiresAt(), shop.timezone()), v.redeemedAt(), local(v.redeemedAt(), shop.timezone()),
                shop.timezone());
    }

    /** Read-only check before confirming. Unknown and other-shop codes answer the same 404. */
    Preview preview(long user, Form form) {
        Shop shop = member(user, form == null ? null : form.shopId());
        String code = normalize(form.code());
        if (code == null) throw new ResponseStatusException(BAD_REQUEST, "券码应为 12 位字母数字");
        VoucherRow v = voucher(code, false).filter(x -> Long.toString(x.shopId()).equals(shop.shopId()))
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "券码无效或不属于本店"));
        return preview(v, shop);
    }

    private record KeyRow(String requestHash, Long redemptionId, String outcome) {}

    Result redeem(long user, Form form, String key, String trace) {
        if (key == null || !KEY.matcher(key).matches())
            return new Result(BAD_REQUEST, "请提供 8～128 位可见字符的 Idempotency-Key", "INVALID_KEY", null, null);
        Shop shop = member(user, form == null ? null : form.shopId());
        String code = normalize(form.code());
        if (code == null) return new Result(BAD_REQUEST, "券码应为 12 位字母数字", "INVALID_CODE", null, null);
        String keyHash = sha256(key);
        String requestHash = sha256(shop.shopId() + "|" + code);
        for (int attempt = 1; ; attempt++) {
            try {
                return tx.execute(status -> redeemOnce(user, shop, code, keyHash, requestHash, trace));
            } catch (DuplicateKeyException | PessimisticLockingFailureException race) {
                // DuplicateKey: the unique key on voucher_redemption.voucher_id, someone else won. Lock failure:
                // MySQL chose this transaction as a deadlock victim. Both rolled back completely; a fresh
                // attempt reads the committed winner (replay or ALREADY_REDEEMED).
                if (attempt >= 3) throw race;
            }
        }
    }

    private Result redeemOnce(long user, Shop shop, String code, String keyHash, String requestHash, String trace) {
        long shopId = Long.parseLong(shop.shopId());
        // The key row is taken first and exclusively (ON DUPLICATE KEY UPDATE locks the existing row X, where
        // INSERT IGNORE took a shared lock that concurrent replays then both tried to upgrade: a deadlock).
        // No plain read may run before it: under REPEATABLE READ the first plain read fixes the snapshot, and a
        // snapshot taken while waiting for the winner would not contain the winner's redemption row.
        db.update("""
            INSERT INTO redeem_key(staff_user_id,key_hash,request_hash,shop_id,outcome,created_at,updated_at)
            VALUES(?,?,?,?,'PENDING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
            ON DUPLICATE KEY UPDATE updated_at=updated_at
            """, user, keyHash, requestHash, shopId);
        KeyRow k = db.queryForObject("""
            SELECT request_hash,redemption_id,outcome FROM redeem_key WHERE staff_user_id=? AND key_hash=? FOR UPDATE
            """, (rs, n) -> new KeyRow(rs.getString(1), (Long) rs.getObject(2, Long.class), rs.getString(3)), user, keyHash);
        // Membership again inside the transaction: a disabled member cannot finish a redemption (the rollback
        // also removes a key row inserted above).
        Integer active = db.query("SELECT 1 FROM shop_member WHERE shop_id=? AND user_id=? AND state='ACTIVE'",
                (rs, n) -> 1, shopId, user).stream().findFirst().orElse(null);
        if (active == null) throw new ResponseStatusException(FORBIDDEN, "没有该门店的核销权限");
        if (!k.requestHash().equals(requestHash))
            return new Result(CONFLICT, "同一请求编号不能用于不同的券或门店", "KEY_REUSED", null, null);
        if (k.redemptionId() != null) return new Result(OK, "同一请求的原核销结果", null, stored(k.redemptionId(), shop, true), null);
        if (!"PENDING".equals(k.outcome())) {
            // Replays a stored refusal with the voucher's current view.
            VoucherRow v = voucher(code, false).filter(x -> x.shopId() == shopId).orElse(null);
            return refusal(k.outcome(), v, shop);
        }
        VoucherRow v = voucher(code, true).filter(x -> x.shopId() == shopId).orElse(null);
        String refused = v == null ? "NOT_FOUND" : "REDEEMED".equals(v.state()) ? "ALREADY_REDEEMED"
                : !v.valid() ? "EXPIRED" : null;
        if (refused == null && db.update("""
                UPDATE voucher SET state='REDEEMED',redeemed_at=UTC_TIMESTAMP(3)
                WHERE id=? AND state='ISSUED' AND expires_at>UTC_TIMESTAMP(3)
                """, v.id()) != 1) refused = "ALREADY_REDEEMED";
        if (refused != null) {
            db.update("UPDATE redeem_key SET outcome=?,updated_at=UTC_TIMESTAMP(3) WHERE staff_user_id=? AND key_hash=?",
                    refused, user, keyHash);
            return refusal(refused, v == null ? null : voucher(code, false).orElse(v), shop);
        }
        long id = ThreadLocalRandom.current().nextLong(1_000_000, 9_000_000_000_000_000L);
        if (faults.failRedemption) log.error("Fault injection: redemption record write fails for voucher {}", v.id());
        // Fault injection writes a NULL into a NOT NULL column: a real database failure after the update.
        // (single-row VALUES: MySQL refuses NULL there even outside strict mode).
        Instant redeemedAt = db.queryForObject("SELECT redeemed_at FROM voucher WHERE id=?",
                (rs, n) -> Campaigns.utc(rs, "redeemed_at"), v.id());
        db.update("""
            INSERT INTO voucher_redemption(id,voucher_id,campaign_id,shop_id,staff_user_id,key_hash,trace_id,
                redeemed_at,created_at)
            VALUES(?,?,?,?,?,?,?,?,UTC_TIMESTAMP(3))
            """, id, v.id(), v.campaignId(), shopId, user, faults.failRedemption ? null : keyHash,
                trace.length() > 64 ? trace.substring(0, 64) : trace, Campaigns.db(redeemedAt));
        db.update("""
            UPDATE redeem_key SET redemption_id=?,outcome='REDEEMED',updated_at=UTC_TIMESTAMP(3)
            WHERE staff_user_id=? AND key_hash=?
            """, id, user, keyHash);
        return new Result(OK, "核销成功", null, stored(id, shop, false), null);
    }

    private static Result refusal(String reason, VoucherRow v, Shop shop) {
        return switch (reason) {
            case "ALREADY_REDEEMED" -> new Result(CONFLICT, "该券已核销，不能重复核销", reason, null,
                    v == null ? null : preview(v, shop));
            case "EXPIRED" -> new Result(CONFLICT, "该券已过期", reason, null, v == null ? null : preview(v, shop));
            default -> new Result(NOT_FOUND, "券码无效或不属于本店", "NOT_FOUND", null, null);
        };
    }

    private Redemption stored(long id, Shop shop, boolean replayed) {
        return db.queryForObject("""
            SELECT r.id,r.voucher_id,c.title,r.shop_id,v.code,r.staff_user_id,r.redeemed_at FROM voucher_redemption r
            JOIN voucher v ON v.id=r.voucher_id JOIN campaign c ON c.id=r.campaign_id WHERE r.id=?
            """, (rs, n) -> {
                Instant at = Campaigns.utc(rs, "redeemed_at");
                return new Redemption(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), shop.shopName(),
                        ClaimService.mask(rs.getString(5)), rs.getString(6), at, local(at, shop.timezone()),
                        shop.timezone(), replayed);
            }, id);
    }

    /** Redemption history of one shop, newest first. Codes are masked. */
    List<Redemption> history(long user, Long shopId, int limit) {
        Shop shop = member(user, shopId);
        return db.query("""
            SELECT r.id,r.voucher_id,c.title,r.shop_id,v.code,r.staff_user_id,r.redeemed_at FROM voucher_redemption r
            JOIN voucher v ON v.id=r.voucher_id JOIN campaign c ON c.id=r.campaign_id
            WHERE r.shop_id=? ORDER BY r.redeemed_at DESC, r.id DESC LIMIT ?
            """, (rs, n) -> {
                Instant at = Campaigns.utc(rs, "redeemed_at");
                return new Redemption(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), shop.shopName(),
                        ClaimService.mask(rs.getString(5)), rs.getString(6), at, local(at, shop.timezone()),
                        shop.timezone(), false);
            }, shopId, Math.max(1, Math.min(limit, 100)));
    }
}
