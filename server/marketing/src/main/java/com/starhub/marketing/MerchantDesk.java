package com.starhub.marketing;

import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * V0.13 merchant workbench. Rights still come only from shop_member (see {@link Merchants#member}):
 * <ul>
 * <li>Applications: a student applies for a shop on their own campus; RuoYi approves (shop + MANAGER
 *     membership in one transaction) or rejects with a reason. One open application or shop per account
 *     (unique generated column), the row lock makes concurrent approvals create one shop.</li>
 * <li>Staff: a MANAGER creates one-time invite codes (hash stored, 24 h) and disables or re-enables STAFF.
 *     Joining locks the invite row, so one code adds exactly one person.</li>
 * <li>Ledger and report: MANAGER sees the whole shop, STAFF only their own redemptions; the report is
 *     MANAGER only. Days are calendar days in the shop's time zone, computed from the same rows as the
 *     ledger, so the daily totals and the ledger always agree.</li>
 * <li>Campaign drafts: a MANAGER drafts a campaign for their shop; RuoYi warms it up as before.</li>
 * </ul>
 */
@Service
public class MerchantDesk {
    static final Set<String> CATEGORIES = Set.of("FOOD", "DRINK", "PRINT", "STATIONERY", "SERVICE", "OTHER");
    static final Pattern INVITE = Pattern.compile("[A-HJ-NP-Z2-9]{10}");
    private static final char[] ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    static final int MAX_OPEN_INVITES = 5;
    static final int MAX_RANGE_DAYS = 92;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Merchants merchants;
    private final Campaigns campaigns;

    MerchantDesk(JdbcTemplate db, PlatformTransactionManager manager, Merchants merchants, Campaigns campaigns) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.merchants = merchants;
        this.campaigns = campaigns;
    }

    public record Apply(String shopName, String category, String address, String intro) {}

    public record Review(Boolean approve, String reason) {}

    public record Application(String id, String userId, String username, String campusId, String shopName,
                              String category, String address, String intro, String state, String reviewReason,
                              String shopId, Instant createdAt, Instant updatedAt) {}

    public record Invite(String code, Instant expiresAt, String expiresAtLocal) {}

    public record Join(String code) {}

    public record Staff(String userId, String name, String role, String state, Instant joinedAt, boolean me) {}

    public record LedgerRow(String redemptionId, String campaignId, String campaignTitle, String code,
                            String staffUserId, String staffName, Instant redeemedAt, String redeemedAtLocal) {}

    public record Ledger(String shopId, String shopName, String timezone, String from, String to, boolean ownOnly,
                         int total, List<LedgerRow> items, String nextCursor) {}

    public record Day(String date, int redeemed) {}

    public record StaffCount(String userId, String name, int redeemed) {}

    public record CampaignStat(String campaignId, String title, String state, int total, int claimed, int redeemed) {}

    public record Report(String shopId, String shopName, String timezone, String from, String to, int redeemed,
                         List<Day> days, List<StaffCount> staff, List<CampaignStat> campaigns) {}

    // ---- applications ----------------------------------------------------------------------------

    private static final String APP = """
        SELECT id,user_id,username,campus_id,shop_name,category,address,intro,state,review_reason,shop_id,
               created_at,updated_at FROM merchant_application
        """;

    private static Application app(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Application(rs.getString("id"), rs.getString("user_id"), rs.getString("username"),
                rs.getString("campus_id"), rs.getString("shop_name"), rs.getString("category"), rs.getString("address"),
                rs.getString("intro"), rs.getString("state"), rs.getString("review_reason"), rs.getString("shop_id"),
                Campaigns.utc(rs, "created_at"), Campaigns.utc(rs, "updated_at"));
    }

    private static String text(String value, int min, int max, String label) {
        String v = value == null ? "" : value.strip();
        if (v.codePointCount(0, v.length()) < min || v.codePointCount(0, v.length()) > max)
            throw new ResponseStatusException(BAD_REQUEST, label + "应为 " + min + "～" + max + " 个字");
        return v;
    }

    Application apply(long user, CoreClient.Profile profile, Apply form, String key) {
        if (key == null || !Merchants.KEY.matcher(key).matches())
            throw new ResponseStatusException(BAD_REQUEST, "请提供 8～128 位可见字符的 Idempotency-Key");
        if (form == null) throw new ResponseStatusException(BAD_REQUEST, "请填写申请信息");
        String name = text(form.shopName(), 2, 30, "店名");
        String address = text(form.address(), 2, 60, "地址");
        String intro = text(form.intro(), 10, 300, "介绍");
        if (form.category() == null || !CATEGORIES.contains(form.category()))
            throw new ResponseStatusException(BAD_REQUEST, "请选择经营类别");
        String request = Merchants.sha256(key);
        Optional<Application> replay = byRequest(user, request);
        if (replay.isPresent()) return same(replay.get(), name, form.category(), address, intro);
        long id = ThreadLocalRandom.current().nextLong(1_000_000, 9_000_000_000_000L);
        try {
            db.update("""
                INSERT INTO merchant_application(id,user_id,username,campus_id,shop_name,category,address,intro,state,
                    request_id,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,'PENDING',?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, id, user, profile.username(), profile.campusId(), name, form.category(), address, intro, request);
        } catch (DuplicateKeyException taken) {
            // Either the same key committed concurrently (replay) or another open application exists.
            replay = byRequest(user, request);
            if (replay.isPresent()) return same(replay.get(), name, form.category(), address, intro);
            throw new ResponseStatusException(CONFLICT, "你已有待审核的申请或已开通门店");
        }
        return db.queryForObject(APP + " WHERE id=?", MerchantDesk::app, id);
    }

    private Optional<Application> byRequest(long user, String request) {
        return db.query(APP + " WHERE user_id=? AND request_id=?", MerchantDesk::app, user, request).stream().findFirst();
    }

    private static Application same(Application a, String name, String category, String address, String intro) {
        if (!a.shopName().equals(name) || !a.category().equals(category) || !a.address().equals(address)
                || !a.intro().equals(intro))
            throw new ResponseStatusException(CONFLICT, "同一请求编号不能用于不同的申请内容");
        return a;
    }

    List<Application> mine(long user) {
        return db.query(APP + " WHERE user_id=? ORDER BY created_at DESC, id DESC LIMIT 10", MerchantDesk::app, user);
    }

    Application withdraw(long user, long id) {
        int changed = db.update("""
            UPDATE merchant_application SET state='WITHDRAWN',updated_at=UTC_TIMESTAMP(3)
            WHERE id=? AND user_id=? AND state='PENDING'
            """, id, user);
        var row = db.query(APP + " WHERE id=? AND user_id=?", MerchantDesk::app, id, user).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "申请不存在"));
        if (changed == 0 && !"WITHDRAWN".equals(row.state()))
            throw new ResponseStatusException(CONFLICT, "申请已处理，不能撤回");
        return row;
    }

    List<Application> queue(String state) {
        if (state == null || !state.matches("PENDING|APPROVED|REJECTED|WITHDRAWN"))
            throw new ResponseStatusException(BAD_REQUEST, "状态无效");
        return db.query(APP + " WHERE state=? ORDER BY created_at, id LIMIT 200", MerchantDesk::app, state);
    }

    Application review(long operator, long id, Review form) {
        if (form == null || form.approve() == null) throw new ResponseStatusException(BAD_REQUEST, "请选择通过或驳回");
        String reason = form.reason() == null ? "" : form.reason().strip();
        if (!form.approve() && reason.isEmpty()) throw new ResponseStatusException(BAD_REQUEST, "驳回时请填写原因");
        if (reason.length() > 200) throw new ResponseStatusException(BAD_REQUEST, "原因最多 200 字");
        return tx.execute(status -> {
            Application a = db.query(APP + " WHERE id=? FOR UPDATE", MerchantDesk::app, id).stream().findFirst()
                    .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "申请不存在"));
            if (!"PENDING".equals(a.state())) throw new ResponseStatusException(CONFLICT, "申请已处理");
            Long shop = null;
            if (form.approve()) {
                shop = ThreadLocalRandom.current().nextLong(100_000, 9_000_000_000_000L);
                db.update("""
                    INSERT INTO shop(id,campus_id,name,timezone,state,created_at,updated_at)
                    VALUES(?,?,?,'Asia/Shanghai','ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    """, shop, Long.parseLong(a.campusId()), a.shopName());
                db.update("""
                    INSERT INTO shop_member(shop_id,user_id,role,display_name,state,created_at,updated_at)
                    VALUES(?,?,'MANAGER',?,'ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    """, shop, Long.parseLong(a.userId()), a.username());
            }
            db.update("""
                UPDATE merchant_application SET state=?,review_reason=?,reviewed_by=?,reviewed_at=UTC_TIMESTAMP(3),
                    shop_id=?,updated_at=UTC_TIMESTAMP(3) WHERE id=? AND state='PENDING'
                """, form.approve() ? "APPROVED" : "REJECTED", reason, operator, shop, id);
            return db.queryForObject(APP + " WHERE id=?", MerchantDesk::app, id);
        });
    }

    // ---- staff -----------------------------------------------------------------------------------

    private Merchants.Shop manager(long user, Long shopId) {
        Merchants.Shop shop = merchants.member(user, shopId);
        if (!"MANAGER".equals(shop.role())) throw new ResponseStatusException(FORBIDDEN, "只有店长可以进行此操作");
        return shop;
    }

    List<Staff> staff(long user, long shopId) {
        manager(user, shopId);
        return db.query("""
            SELECT user_id,display_name,role,state,created_at FROM shop_member WHERE shop_id=?
            ORDER BY role='MANAGER' DESC, state, created_at, id
            """, (rs, n) -> new Staff(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                Campaigns.utc(rs, "created_at"), rs.getLong(1) == user), shopId);
    }

    Invite invite(long user, long shopId) {
        Merchants.Shop shop = manager(user, shopId);
        return tx.execute(status -> {
            // The shop row serializes invite creation, so the open-invite cap holds under concurrency.
            db.query("SELECT id FROM shop WHERE id=? FOR UPDATE", (rs, n) -> 1, shopId);
            Integer open = db.queryForObject("""
                SELECT COUNT(*) FROM shop_invite WHERE shop_id=? AND used_by IS NULL AND expires_at>UTC_TIMESTAMP(3)
                """, Integer.class, shopId);
            if (open != null && open >= MAX_OPEN_INVITES)
                throw new ResponseStatusException(CONFLICT, "未使用的邀请码最多 " + MAX_OPEN_INVITES + " 个，请等待使用或过期");
            char[] code = new char[10];
            var random = new java.security.SecureRandom();
            for (int i = 0; i < code.length; i++) code[i] = ALPHABET[random.nextInt(ALPHABET.length)];
            String value = new String(code);
            db.update("""
                INSERT INTO shop_invite(code_hash,shop_id,created_by,expires_at,created_at)
                VALUES(?,?,?,UTC_TIMESTAMP(3)+INTERVAL 1 DAY,UTC_TIMESTAMP(3))
                """, Merchants.sha256(value), shopId, user);
            Instant expires = db.queryForObject("SELECT expires_at FROM shop_invite WHERE code_hash=?",
                    (rs, n) -> Campaigns.utc(rs, "expires_at"), Merchants.sha256(value));
            return new Invite(value, expires, Merchants.local(expires, shop.timezone()));
        });
    }

    static String normalizeInvite(String code) {
        if (code == null) return null;
        String v = code.strip().toUpperCase(Locale.ROOT).replaceAll("[\\s-]", "");
        return INVITE.matcher(v).matches() ? v : null;
    }

    Merchants.Shop join(long user, CoreClient.Profile profile, Join form) {
        String code = normalizeInvite(form == null ? null : form.code());
        if (code == null) throw new ResponseStatusException(BAD_REQUEST, "邀请码应为 10 位字母数字");
        String hash = Merchants.sha256(code);
        long shopId = tx.execute(status -> {
            var invite = db.query("""
                SELECT i.shop_id,i.used_by,i.expires_at>UTC_TIMESTAMP(3),s.campus_id FROM shop_invite i
                JOIN shop s ON s.id=i.shop_id WHERE i.code_hash=? AND s.state='ACTIVE' FOR UPDATE OF i
                """, (rs, n) -> new long[]{rs.getLong(1), rs.getObject(2) == null ? 0 : 1, rs.getBoolean(3) ? 1 : 0,
                    rs.getLong(4)}, hash).stream().findFirst().orElse(null);
            if (invite == null || invite[1] == 1 || invite[2] == 0)
                throw new ResponseStatusException(NOT_FOUND, "邀请码无效、已使用或已过期");
            if (invite[3] != profile.campusId()) throw new ResponseStatusException(NOT_FOUND, "邀请码无效、已使用或已过期");
            var member = db.query("SELECT role,state FROM shop_member WHERE shop_id=? AND user_id=? FOR UPDATE",
                    (rs, n) -> new String[]{rs.getString(1), rs.getString(2)}, invite[0], user);
            if (!member.isEmpty() && "ACTIVE".equals(member.getFirst()[1]))
                throw new ResponseStatusException(CONFLICT, "你已经是该门店的成员");
            if (member.isEmpty()) db.update("""
                INSERT INTO shop_member(shop_id,user_id,role,display_name,state,created_at,updated_at)
                VALUES(?,?,'STAFF',?,'ACTIVE',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, invite[0], user, profile.username());
            else db.update("""
                UPDATE shop_member SET state='ACTIVE',display_name=?,updated_at=UTC_TIMESTAMP(3)
                WHERE shop_id=? AND user_id=?
                """, profile.username(), invite[0], user);
            if (db.update("""
                    UPDATE shop_invite SET used_by=?,used_at=UTC_TIMESTAMP(3)
                    WHERE code_hash=? AND used_by IS NULL AND expires_at>UTC_TIMESTAMP(3)
                    """, user, hash) != 1) throw new ResponseStatusException(NOT_FOUND, "邀请码无效、已使用或已过期");
            return invite[0];
        });
        return merchants.member(user, shopId);
    }

    Staff setActive(long user, long shopId, long member, boolean active) {
        manager(user, shopId);
        if (member == user) throw new ResponseStatusException(CONFLICT, "不能停用自己");
        var role = db.query("SELECT role FROM shop_member WHERE shop_id=? AND user_id=?", (rs, n) -> rs.getString(1),
                shopId, member).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "该账号不是本店成员"));
        if (!"STAFF".equals(role)) throw new ResponseStatusException(CONFLICT, "只能停用或恢复店员");
        db.update("UPDATE shop_member SET state=?,updated_at=UTC_TIMESTAMP(3) WHERE shop_id=? AND user_id=?",
                active ? "ACTIVE" : "DISABLED", shopId, member);
        return staff(user, shopId).stream().filter(s -> s.userId().equals(Long.toString(member))).findFirst().orElseThrow();
    }

    // ---- ledger and report -----------------------------------------------------------------------

    record Range(LocalDate from, LocalDate to, Instant start, Instant end) {}

    static Range range(String from, String to, String timezone, LocalDate today) {
        ZoneId zone;
        try {
            zone = ZoneId.of(timezone);
        } catch (DateTimeException invalid) {
            zone = ZoneOffset.UTC;
        }
        LocalDate end, start;
        try {
            end = to == null || to.isBlank() ? today : LocalDate.parse(to);
            start = from == null || from.isBlank() ? end.minusDays(6) : LocalDate.parse(from);
        } catch (DateTimeParseException bad) {
            throw new ResponseStatusException(BAD_REQUEST, "日期格式应为 yyyy-MM-dd");
        }
        if (start.isAfter(end)) throw new ResponseStatusException(BAD_REQUEST, "开始日期不能晚于结束日期");
        if (start.plusDays(MAX_RANGE_DAYS - 1).isBefore(end))
            throw new ResponseStatusException(BAD_REQUEST, "查询范围最长 " + MAX_RANGE_DAYS + " 天");
        return new Range(start, end, start.atStartOfDay(zone).toInstant(), end.plusDays(1).atStartOfDay(zone).toInstant());
    }

    private LocalDate today(String timezone) {
        try {
            return LocalDate.ofInstant(campaigns.now(), ZoneId.of(timezone));
        } catch (DateTimeException invalid) {
            return LocalDate.ofInstant(campaigns.now(), ZoneOffset.UTC);
        }
    }

    Ledger ledger(long user, long shopId, String from, String to, String cursor, int limit) {
        Merchants.Shop shop = merchants.member(user, shopId);
        boolean own = !"MANAGER".equals(shop.role());
        Range r = range(from, to, shop.timezone(), today(shop.timezone()));
        String scope = " WHERE r.shop_id=? AND r.redeemed_at>=? AND r.redeemed_at<?" + (own ? " AND r.staff_user_id=?" : "");
        List<Object> args = new ArrayList<>(List.of(shopId, Campaigns.db(r.start()), Campaigns.db(r.end())));
        if (own) args.add(user);
        Integer total = db.queryForObject("SELECT COUNT(*) FROM voucher_redemption r" + scope, Integer.class, args.toArray());
        String page = scope;
        if (cursor != null && !cursor.isBlank()) {
            String[] parts = cursor.split(":");
            try {
                if (parts.length != 2) throw new NumberFormatException();
                Instant at = Instant.ofEpochMilli(Long.parseLong(parts[0]));
                long id = Long.parseLong(parts[1]);
                page += " AND (r.redeemed_at<? OR (r.redeemed_at=? AND r.id<?))";
                args.addAll(List.of(Campaigns.db(at), Campaigns.db(at), id));
            } catch (NumberFormatException bad) {
                throw new ResponseStatusException(BAD_REQUEST, "翻页参数无效");
            }
        }
        int size = Math.max(1, Math.min(limit, 100));
        args.add(size + 1);
        List<LedgerRow> rows = new ArrayList<>(db.query("""
            SELECT r.id,r.campaign_id,c.title,v.code,r.staff_user_id,IFNULL(m.display_name,''),r.redeemed_at
            FROM voucher_redemption r JOIN voucher v ON v.id=r.voucher_id JOIN campaign c ON c.id=r.campaign_id
            LEFT JOIN shop_member m ON m.shop_id=r.shop_id AND m.user_id=r.staff_user_id
            """ + page + " ORDER BY r.redeemed_at DESC, r.id DESC LIMIT ?", (rs, n) -> {
                Instant at = Campaigns.utc(rs, "redeemed_at");
                return new LedgerRow(rs.getString(1), rs.getString(2), rs.getString(3), ClaimService.mask(rs.getString(4)),
                        rs.getString(5), rs.getString(6), at, Merchants.local(at, shop.timezone()));
            }, args.toArray()));
        String next = null;
        if (rows.size() > size) {
            rows.remove(size);
            LedgerRow last = rows.getLast();
            next = last.redeemedAt().toEpochMilli() + ":" + last.redemptionId();
        }
        return new Ledger(shop.shopId(), shop.shopName(), shop.timezone(), r.from().toString(), r.to().toString(), own,
                total == null ? 0 : total, rows, next);
    }

    Report report(long user, long shopId, String from, String to) {
        Merchants.Shop shop = manager(user, shopId);
        Range r = range(from, to, shop.timezone(), today(shop.timezone()));
        ZoneId zone;
        try {
            zone = ZoneId.of(shop.timezone());
        } catch (DateTimeException invalid) {
            zone = ZoneOffset.UTC;
        }
        Map<LocalDate, Integer> days = new TreeMap<>();
        for (LocalDate d = r.from(); !d.isAfter(r.to()); d = d.plusDays(1)) days.put(d, 0);
        Map<String, Integer> perStaff = new HashMap<>();
        Map<String, String> names = new HashMap<>();
        final ZoneId z = zone;
        db.query("""
            SELECT r.redeemed_at,r.staff_user_id,IFNULL(m.display_name,'') FROM voucher_redemption r
            LEFT JOIN shop_member m ON m.shop_id=r.shop_id AND m.user_id=r.staff_user_id
            WHERE r.shop_id=? AND r.redeemed_at>=? AND r.redeemed_at<?
            """, rs -> {
                LocalDate d = LocalDate.ofInstant(Campaigns.utc(rs, "redeemed_at"), z);
                days.merge(d, 1, Integer::sum);
                perStaff.merge(rs.getString(2), 1, Integer::sum);
                names.put(rs.getString(2), rs.getString(3));
            }, shopId, Campaigns.db(r.start()), Campaigns.db(r.end()));
        List<Day> list = days.entrySet().stream().map(e -> new Day(e.getKey().toString(), e.getValue())).toList();
        List<StaffCount> staff = perStaff.entrySet().stream()
                .map(e -> new StaffCount(e.getKey(), names.get(e.getKey()), e.getValue()))
                .sorted(Comparator.comparingInt(StaffCount::redeemed).reversed().thenComparing(StaffCount::userId)).toList();
        List<CampaignStat> stats = db.query("""
            SELECT c.id,c.title,c.state,c.total,
              (SELECT COUNT(*) FROM voucher v WHERE v.campaign_id=c.id),
              (SELECT COUNT(*) FROM voucher_redemption x WHERE x.campaign_id=c.id)
            FROM campaign c WHERE c.shop_id=? ORDER BY c.start_at DESC, c.id DESC LIMIT 20
            """, (rs, n) -> new CampaignStat(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                rs.getInt(5), rs.getInt(6)), shopId);
        int sum = list.stream().mapToInt(Day::redeemed).sum();
        return new Report(shop.shopId(), shop.shopName(), shop.timezone(), r.from().toString(), r.to().toString(), sum,
                list, staff, stats);
    }

    // ---- campaign drafts -------------------------------------------------------------------------

    List<Campaigns.Campaign> campaignsOf(long user, long shopId) {
        manager(user, shopId);
        return db.query(Campaigns.SELECT + " WHERE c.shop_id=? ORDER BY c.created_at DESC, c.id DESC LIMIT 50",
                Campaigns::map, shopId);
    }

    Campaigns.Campaign draft(long user, long shopId, Campaigns.Form form, String trace) {
        manager(user, shopId);
        if (form == null) throw new ResponseStatusException(BAD_REQUEST, "请填写活动信息");
        var own = new Campaigns.Form(shopId, form.title(), form.description(), form.startAt(), form.endAt(),
                form.voucherExpiresAt(), form.total(), null);
        return tx.execute(status -> {
            Campaigns.Campaign c = campaigns.create(user, own, trace);
            campaigns.event(c.id(), "MERCHANT_DRAFT", user, "drafted by shop manager", trace);
            return c;
        });
    }
}
