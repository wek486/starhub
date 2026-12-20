package com.starhub.core;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * V0.24 self-service account center: profile, privacy, credentials (set / change / forgot password),
 * verified email, WeChat unbind / rebind, block list, public homepage and self-service deletion.
 * Every sensitive change asks for proof of identity again (password, or a fresh WeChat code for
 * accounts that have no password yet) and leaves a SECURITY notice.
 */
@Service
class Accounts {
    static final Duration DELETION_COOLING = Duration.ofDays(7);
    static final int MAX_BLOCKS = 500;
    static final Set<String> GENDERS = Set.of("UNKNOWN", "MALE", "FEMALE", "OTHER");
    static final Set<String> VISIBILITY = Set.of("PUBLIC", "CAMPUS", "PRIVATE");

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final BCryptPasswordEncoder passwords;
    private final StudentMapper users;
    private final SessionStore sessions;
    private final NoticeCenter notices;
    private final WechatExchange wechat;
    private final WechatAccounts wechatAccounts;
    private final EmailCodes codes;
    private final SecurityMail mail;

    Accounts(JdbcTemplate db, PlatformTransactionManager manager, BCryptPasswordEncoder passwords, StudentMapper users,
             SessionStore sessions, NoticeCenter notices, WechatExchange wechat, WechatAccounts wechatAccounts,
             EmailCodes codes, SecurityMail mail) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.passwords = passwords;
        this.users = users;
        this.sessions = sessions;
        this.notices = notices;
        this.wechat = wechat;
        this.wechatAccounts = wechatAccounts;
        this.codes = codes;
        this.mail = mail;
    }

    // ---- shapes ---------------------------------------------------------------------------------

    record Proof(String password, String wechatCode) {}
    record ProfileForm(String nickname, String bio, String gender, String avatarId) {}
    record Privacy(String profileVisibility, boolean showListings, boolean showGender, boolean loginAlertEmail) {}
    record Wechat(boolean configured, boolean bound, Instant boundAt) {}
    record Email(String address, Instant verifiedAt) {}
    record Summary(String id, String username, boolean usernameEditable, long campusId, String campusName,
                   String nickname, String bio, String gender, String avatar, boolean passwordSet,
                   Wechat wechat, Email email, Privacy privacy, Instant deleteAfter, boolean mailConfigured) {}
    record PasswordForm(String current, String wechatCode, String password, String username) {}
    record ListingCard(String id, String title, long priceCent, String image) {}
    record PublicProfile(String id, String username, String nickname, String bio, String gender, String avatar,
                         String campusName, boolean self, boolean blockedByMe, boolean limited, List<ListingCard> listings) {}
    record Blocked(String userId, String name, String avatar, Instant blockedAt) {}

    // ---- helpers --------------------------------------------------------------------------------

    StudentMapper.Account require(long user) {
        var a = users.byId(user);
        if (a == null || !a.active()) throw SessionStore.unauthorized();
        return a;
    }

    static Instant utc(LocalDateTime t) { return t == null ? null : t.toInstant(ZoneOffset.UTC); }

    /** Password policy for new passwords: 8-64 characters, two kinds of characters, not the account name. */
    static String passwordProblem(String password, String username) {
        if (password == null || password.length() < 8) return "密码至少 8 位";
        if (password.codePointCount(0, password.length()) > 64 || password.getBytes(StandardCharsets.UTF_8).length > 72)
            return "密码最多 64 位";
        if (!password.equals(password.strip())) return "密码首尾不能是空格";
        int kinds = (password.matches("(?s).*\\p{L}.*") ? 1 : 0) + (password.matches("(?s).*\\p{N}.*") ? 1 : 0)
                + (password.matches("(?s).*[^\\p{L}\\p{N}].*") ? 1 : 0);
        if (kinds < 2) return "密码需包含字母、数字、符号中的至少两种";
        if (username != null && username.length() >= 4 && password.toLowerCase(Locale.ROOT).contains(username.toLowerCase(Locale.ROOT)))
            return "密码不能包含账号名";
        return null;
    }

    static String usernameProblem(String username) {
        if (username == null || !username.matches("[A-Za-z][A-Za-z0-9_]{3,31}")) return "账号名为 4～32 位字母、数字或下划线，以字母开头";
        String lower = username.toLowerCase(Locale.ROOT);
        if (lower.startsWith("wx_") || lower.startsWith("del_") || lower.startsWith("admin")) return "该账号名为系统保留，请换一个";
        return null;
    }

    static String clean(String text, int max, boolean multiline, String field) {
        String v = text == null ? "" : text.replace("\r\n", "\n").strip();
        if (!multiline && v.contains("\n")) throw new ResponseStatusException(BAD_REQUEST, field + "不能换行");
        if (v.chars().anyMatch(c -> c != '\n' && Character.isISOControl(c)) || v.contains("\u202e"))
            throw new ResponseStatusException(BAD_REQUEST, field + "包含不可见字符");
        if (v.split("\n", -1).length > 4) throw new ResponseStatusException(BAD_REQUEST, field + "最多 4 行");
        if (v.codePointCount(0, v.length()) > max) throw new ResponseStatusException(BAD_REQUEST, field + "最多 " + max + " 字");
        return v;
    }

    /** Re-authentication: the account password, or a fresh WeChat code of the bound WeChat. */
    void prove(StudentMapper.Account a, Proof p) {
        sessions.throttle("proof:" + a.username());
        if (p != null && p.password() != null && !p.password().isEmpty()) {
            if (!a.passwordSet()) throw new ResponseStatusException(FORBIDDEN, "账号还没有设置密码，请用微信确认");
            if (p.password().getBytes(StandardCharsets.UTF_8).length > 72 || !passwords.matches(p.password(), a.passwordHash()))
                throw new ResponseStatusException(FORBIDDEN, "密码错误，请重新输入");
            return;
        }
        if (p != null && p.wechatCode() != null && !p.wechatCode().isBlank()) {
            String identity = wechat.exchange(p.wechatCode());
            if (!Long.valueOf(a.id()).equals(wechatAccounts.owner(identity)))
                throw new ResponseStatusException(FORBIDDEN, "请使用已绑定此账号的微信确认");
            return;
        }
        throw new ResponseStatusException(BAD_REQUEST, a.passwordSet() ? "请输入登录密码确认身份" : "请在小程序中用微信确认身份");
    }

    private void ensureProfile(long user) {
        db.update("""
            INSERT INTO user_profile(user_id,updated_at) VALUES(?,UTC_TIMESTAMP(3))
            ON DUPLICATE KEY UPDATE user_id=user_id
            """, user);
    }

    private Map<String, Object> profileRow(long user) {
        var rows = db.queryForList("""
            SELECT nickname,bio,gender,avatar_id,profile_visibility,show_listings,show_gender,login_alert_email
            FROM user_profile WHERE user_id=?""", user);
        if (!rows.isEmpty()) return rows.getFirst();
        Map<String, Object> d = new HashMap<>();
        d.put("nickname", ""); d.put("bio", ""); d.put("gender", "UNKNOWN"); d.put("avatar_id", null);
        d.put("profile_visibility", "CAMPUS"); d.put("show_listings", true); d.put("show_gender", false);
        d.put("login_alert_email", true);
        return d;
    }

    private static boolean flag(Object v) {
        return v instanceof Boolean b ? b : v instanceof Number n && n.intValue() != 0;
    }

    String email(long user) {
        return db.queryForList("SELECT email FROM user_email WHERE user_id=?", String.class, user).stream().findFirst().orElse(null);
    }

    private void securityNotice(long user, String title, String body, String dedupe) {
        notices.add(user, "SECURITY", title, body, "security", dedupe);
    }

    private void alertMail(long user, String subject, String text) {
        String address = email(user);
        if (address != null) mail.sendLater(address, subject, text + "\n\n如果不是你本人操作，请立即修改密码或联系平台管理员。\n\n—— 星集 StarHub");
    }

    // ---- summary, profile, privacy ----------------------------------------------------------------

    Summary summary(long user) {
        var a = require(user);
        var p = profileRow(user);
        var mailRow = db.queryForList("SELECT email,verified_at FROM user_email WHERE user_id=?", user);
        Email email = mailRow.isEmpty() ? null : new Email(EmailCodes.mask((String) mailRow.getFirst().get("email")),
                utc(ts(mailRow.getFirst().get("verified_at"))));
        Privacy privacy = new Privacy((String) p.get("profile_visibility"), flag(p.get("show_listings")),
                flag(p.get("show_gender")), flag(p.get("login_alert_email")));
        return new Summary(Long.toString(a.id()), a.username(), usernameEditable(a), a.campusId(), a.campusName(),
                (String) p.get("nickname"), (String) p.get("bio"), (String) p.get("gender"), (String) p.get("avatar_id"),
                a.passwordSet(), new Wechat(wechat.configured(), wechatAccounts.bound(user), wechatAccounts.boundAt(user)),
                email, privacy, utc(a.deleteAfter()), mail.configured());
    }

    static LocalDateTime ts(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDateTime t) return t;
        if (v instanceof java.sql.Timestamp t) return t.toLocalDateTime();
        throw new IllegalStateException(v.getClass().getName());
    }

    static boolean usernameEditable(StudentMapper.Account a) {
        return !a.passwordSet() && a.username().startsWith("wx_");
    }

    Summary updateProfile(long user, ProfileForm form) {
        require(user);
        if (form == null) throw new ResponseStatusException(BAD_REQUEST, "请填写资料");
        String nickname = clean(form.nickname(), 20, false, "昵称");
        String bio = clean(form.bio(), 120, true, "个人简介");
        String gender = form.gender() == null ? "UNKNOWN" : form.gender();
        if (!GENDERS.contains(gender)) throw new ResponseStatusException(BAD_REQUEST, "性别选项无效");
        String avatar = form.avatarId() == null || form.avatarId().isBlank() ? null : form.avatarId();
        if (avatar != null && (!avatar.matches("[a-f0-9]{32}")
                || db.queryForList("SELECT id FROM media_object WHERE id=? AND owner_id=?", String.class, avatar, user).isEmpty()))
            throw new ResponseStatusException(BAD_REQUEST, "头像需为自己上传的图片");
        db.update("""
            INSERT INTO user_profile(user_id,nickname,bio,gender,avatar_id,updated_at) VALUES(?,?,?,?,?,UTC_TIMESTAMP(3))
            ON DUPLICATE KEY UPDATE nickname=VALUES(nickname),bio=VALUES(bio),gender=VALUES(gender),
              avatar_id=VALUES(avatar_id),updated_at=VALUES(updated_at)
            """, user, nickname, bio, gender, avatar);
        return summary(user);
    }

    Summary updatePrivacy(long user, Privacy form) {
        require(user);
        if (form == null || form.profileVisibility() == null || !VISIBILITY.contains(form.profileVisibility()))
            throw new ResponseStatusException(BAD_REQUEST, "主页可见范围应为 PUBLIC、CAMPUS 或 PRIVATE");
        ensureProfile(user);
        db.update("""
            UPDATE user_profile SET profile_visibility=?,show_listings=?,show_gender=?,login_alert_email=?,updated_at=UTC_TIMESTAMP(3)
            WHERE user_id=?""", form.profileVisibility(), form.showListings(), form.showGender(), form.loginAlertEmail(), user);
        return summary(user);
    }

    // ---- passwords --------------------------------------------------------------------------------

    Summary changePassword(long user, String keepSid, PasswordForm form) {
        var a = require(user);
        if (form == null) throw new ResponseStatusException(BAD_REQUEST, "请填写新密码");
        prove(a, new Proof(form.current(), form.wechatCode()));
        String username = a.username();
        if (form.username() != null && !form.username().isBlank() && !form.username().equals(a.username())) {
            if (!usernameEditable(a)) throw new ResponseStatusException(BAD_REQUEST, "账号名设置后不能再修改");
            String problem = usernameProblem(form.username());
            if (problem != null) throw new ResponseStatusException(BAD_REQUEST, problem);
            username = form.username();
        }
        String problem = passwordProblem(form.password(), username);
        if (problem != null) throw new ResponseStatusException(BAD_REQUEST, problem);
        boolean first = !a.passwordSet();
        String finalName = username;
        try {
            tx.executeWithoutResult(s -> {
                if (db.update("""
                    UPDATE student_account SET username=?,password_hash=?,password_set=TRUE,password_changed_at=UTC_TIMESTAMP(3)
                    WHERE user_id=? AND state='ACTIVE'""", finalName, passwords.encode(form.password()), user) != 1)
                    throw SessionStore.unauthorized();
                securityNotice(user, first ? "已设置登录密码" : "登录密码已修改",
                    first ? "今后也可以用账号 " + finalName + " 和密码登录，微信不可用时仍能找回账号。"
                          : "其他设备已退出登录。如果不是你本人操作，请立即找回密码。", null);
            });
        } catch (DuplicateKeyException taken) {
            throw new ResponseStatusException(CONFLICT, "该账号名已被使用，请换一个");
        }
        sessions.revokeAll(user, keepSid);
        alertMail(user, first ? "星集账号已设置登录密码" : "星集账号密码已修改",
            "你的星集账号 " + finalName + (first ? " 刚刚设置了登录密码。" : " 的登录密码刚刚被修改，其他设备已退出登录。"));
        return summary(user);
    }

    record Forgot(String username, String email) {}
    record Reset(String username, String email, String code, String password) {}

    /** Always answers the same way whether or not the account and the address match. */
    void forgot(Forgot form) {
        if (form == null || form.username() == null || !form.username().matches("[A-Za-z0-9_]{1,64}"))
            throw new ResponseStatusException(BAD_REQUEST, "请输入正确的账号");
        String email = EmailCodes.normalize(form.email());
        if (email == null) throw new ResponseStatusException(BAD_REQUEST, "请输入正确的邮箱地址");
        if (!mail.configured()) throw SecurityMail.unavailable();
        sessions.throttle("forgot:" + form.username());
        var a = users.find(form.username());
        if (a == null || !a.active() || !email.equals(email(a.id()))) return;
        String code;
        try { code = codes.issue("reset", a.id(), email); }
        catch (ResponseStatusException tooSoon) { return; }
        mail.sendLater(email, "星集找回密码验证码",
            "你正在找回星集账号 " + a.username() + " 的密码，验证码：" + code + "\n\n10 分钟内有效。不要把验证码告诉任何人。"
                + "\n如果不是你本人操作，请忽略本邮件，你的密码不会被修改。\n\n—— 星集 StarHub");
    }

    void reset(Reset form) {
        if (form == null || form.username() == null || !form.username().matches("[A-Za-z0-9_]{1,64}"))
            throw new ResponseStatusException(BAD_REQUEST, "请输入正确的账号");
        sessions.throttle("reset:" + form.username());
        String email = EmailCodes.normalize(form.email());
        var a = users.find(form.username());
        String problem = passwordProblem(form.password(), a == null ? form.username() : a.username());
        if (problem != null) throw new ResponseStatusException(BAD_REQUEST, problem);
        if (a == null || !a.active() || email == null || !email.equals(email(a.id())))
            throw new ResponseStatusException(BAD_REQUEST, "验证码错误或已过期");
        codes.verify("reset", a.id(), form.code(), email);
        tx.executeWithoutResult(s -> {
            db.update("""
                UPDATE student_account SET password_hash=?,password_set=TRUE,password_changed_at=UTC_TIMESTAMP(3)
                WHERE user_id=? AND state='ACTIVE'""", passwords.encode(form.password()), a.id());
            securityNotice(a.id(), "已通过邮箱重置密码", "所有设备已退出登录。如果不是你本人操作，请立即联系平台管理员。", null);
        });
        sessions.revokeAll(a.id(), null);
        alertMail(a.id(), "星集账号密码已重置", "你的星集账号 " + a.username() + " 刚刚通过邮箱验证码重置了密码，所有设备已退出登录。");
    }

    // ---- email --------------------------------------------------------------------------------

    record EmailRequest(String email, String password, String wechatCode) {}
    record EmailSent(String sentTo, int expiresIn) {}

    EmailSent emailCode(long user, EmailRequest form) {
        var a = require(user);
        String email = EmailCodes.normalize(form == null ? null : form.email());
        if (email == null) throw new ResponseStatusException(BAD_REQUEST, "请输入正确的邮箱地址");
        prove(a, new Proof(form.password(), form.wechatCode()));
        if (email.equals(email(user))) throw new ResponseStatusException(CONFLICT, "已经绑定了这个邮箱");
        if (!db.queryForList("SELECT user_id FROM user_email WHERE email=? AND user_id<>?", Long.class, email, user).isEmpty())
            throw new ResponseStatusException(CONFLICT, "该邮箱已绑定其他星集账号");
        if (!mail.configured()) throw SecurityMail.unavailable();
        String code = codes.issue("bind", user, email);
        try {
            mail.send(email, "星集邮箱验证码", "你正在为星集账号 " + a.username() + " 绑定邮箱，验证码：" + code
                + "\n\n10 分钟内有效。绑定后可用此邮箱找回密码、接收异常登录提醒。\n如果不是你本人操作，请忽略本邮件。\n\n—— 星集 StarHub");
        } catch (ResponseStatusException failed) {
            codes.cancel("bind", user);
            throw failed;
        }
        return new EmailSent(EmailCodes.mask(email), EmailCodes.TTL_SECONDS);
    }

    record Code(String code) {}

    Summary emailVerify(long user, Code form) {
        require(user);
        String email = codes.verify("bind", user, form == null ? null : form.code(), null);
        try {
            tx.executeWithoutResult(s -> {
                db.update("""
                    INSERT INTO user_email(user_id,email,verified_at) VALUES(?,?,UTC_TIMESTAMP(3))
                    ON DUPLICATE KEY UPDATE email=VALUES(email),verified_at=VALUES(verified_at)""", user, email);
                securityNotice(user, "已绑定邮箱", EmailCodes.mask(email) + " 可用于找回密码和接收异常登录提醒。", null);
            });
        } catch (DuplicateKeyException taken) {
            throw new ResponseStatusException(CONFLICT, "该邮箱已绑定其他星集账号");
        }
        return summary(user);
    }

    Summary emailRemove(long user, Proof proof) {
        var a = require(user);
        prove(a, proof);
        String old = email(user);
        if (old == null) return summary(user);
        tx.executeWithoutResult(s -> {
            db.update("DELETE FROM user_email WHERE user_id=?", user);
            securityNotice(user, "已解绑邮箱", EmailCodes.mask(old) + " 已从账号移除，不能再用它找回密码。", null);
        });
        mail.sendLater(old, "星集账号已解绑此邮箱", "你的星集账号 " + a.username() + " 已解绑此邮箱。如果不是你本人操作，请立即联系平台管理员。\n\n—— 星集 StarHub");
        return summary(user);
    }

    // ---- WeChat unbind ------------------------------------------------------------------------

    Summary unbindWechat(long user, Proof proof) {
        var a = require(user);
        if (!a.passwordSet()) throw new ResponseStatusException(CONFLICT, "请先设置登录密码，否则解绑后将无法登录");
        if (proof == null || proof.password() == null || proof.password().isEmpty())
            throw new ResponseStatusException(BAD_REQUEST, "请输入登录密码确认身份");
        prove(a, new Proof(proof.password(), null));
        tx.executeWithoutResult(s -> {
            if (wechatAccounts.unbind(user) > 0)
                securityNotice(user, "已解绑微信", "该微信不能再登录此账号，请使用账号密码登录。", null);
        });
        return summary(user);
    }

    // ---- homepage and block list --------------------------------------------------------------

    private static final String NAME = "COALESCE(NULLIF(p.nickname,''),a.username)";

    PublicProfile homepage(long viewer, long target) {
        var me = require(viewer);
        var t = users.byId(target);
        if (t == null || !t.active()) throw new ResponseStatusException(NOT_FOUND, "用户不存在或已注销");
        boolean self = viewer == target;
        if (!self && blocks(target, viewer)) throw new ResponseStatusException(NOT_FOUND, "对方主页暂不可见");
        var p = profileRow(target);
        boolean sameCampus = me.campusId() == t.campusId();
        String visibility = (String) p.get("profile_visibility");
        boolean limited = !self && ("PRIVATE".equals(visibility) || ("CAMPUS".equals(visibility) && !sameCampus));
        boolean blockedByMe = !self && blocks(viewer, target);
        String nickname = (String) p.get("nickname");
        if (limited)
            return new PublicProfile(Long.toString(target), t.username(), nickname, "", "UNKNOWN", (String) p.get("avatar_id"),
                    "", false, blockedByMe, true, List.of());
        List<ListingCard> listings = List.of();
        if ((self || flag(p.get("show_listings"))) && sameCampus)
            listings = db.query("""
                SELECT l.id,l.title,l.price_cent,
                  (SELECT i.object_key FROM listing_image i WHERE i.listing_id=l.id ORDER BY i.position LIMIT 1) AS image
                FROM listing l WHERE l.seller_id=? AND l.campus_id=? AND l.status='ON_SALE'
                ORDER BY l.published_at DESC, l.id DESC LIMIT 20
                """, (rs, n) -> new ListingCard(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getString(4)), target, t.campusId());
        return new PublicProfile(Long.toString(target), t.username(), nickname, (String) p.get("bio"),
                self || flag(p.get("show_gender")) ? (String) p.get("gender") : "UNKNOWN", (String) p.get("avatar_id"),
                t.campusName(), self, blockedByMe, false, listings);
    }

    boolean blocks(long user, long other) {
        return !db.queryForList("SELECT 1 FROM user_block WHERE user_id=? AND blocked_id=?", Integer.class, user, other).isEmpty();
    }

    /** Either side blocked the other (IM refuses new conversations and messages). */
    boolean blockedBetween(long a, long b) {
        return !db.queryForList("SELECT 1 FROM user_block WHERE (user_id=? AND blocked_id=?) OR (user_id=? AND blocked_id=?)",
                Integer.class, a, b, b, a).isEmpty();
    }

    List<Blocked> blockList(long user) {
        require(user);
        return db.query("SELECT b.blocked_id," + NAME + ",p.avatar_id,b.created_at FROM user_block b " +
                "JOIN student_account a ON a.user_id=b.blocked_id LEFT JOIN user_profile p ON p.user_id=b.blocked_id " +
                "WHERE b.user_id=? ORDER BY b.created_at DESC, b.blocked_id LIMIT " + MAX_BLOCKS,
            (rs, n) -> new Blocked(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getObject(4, LocalDateTime.class).toInstant(ZoneOffset.UTC)), user);
    }

    void block(long user, long target) {
        require(user);
        if (user == target) throw new ResponseStatusException(BAD_REQUEST, "不能拉黑自己");
        var t = users.byId(target);
        if (t == null || "DELETED".equals(t.state())) throw new ResponseStatusException(NOT_FOUND, "用户不存在或已注销");
        if (blocks(user, target)) return;
        Integer count = db.queryForObject("SELECT COUNT(*) FROM user_block WHERE user_id=?", Integer.class, user);
        if (count != null && count >= MAX_BLOCKS) throw new ResponseStatusException(CONFLICT, "黑名单最多 " + MAX_BLOCKS + " 人");
        try {
            db.update("INSERT INTO user_block(user_id,blocked_id,created_at) VALUES(?,?,UTC_TIMESTAMP(3))", user, target);
        } catch (DuplicateKeyException already) { /* a concurrent identical request won */ }
    }

    void unblock(long user, long target) {
        require(user);
        db.update("DELETE FROM user_block WHERE user_id=? AND blocked_id=?", user, target);
    }

    // ---- self-service deletion ----------------------------------------------------------------

    /** Things that must be finished first. Empty means the account can be deleted. */
    List<String> deletionBlockers(long user) {
        List<String> out = new ArrayList<>();
        Integer orders = db.queryForObject("""
            SELECT COUNT(*) FROM trade_order WHERE (buyer_id=? OR seller_id=?) AND state IN ('RESERVED','HANDED_OVER','MANUAL_REVIEW')
            """, Integer.class, user, user);
        if (orders != null && orders > 0) out.add("还有 " + orders + " 笔进行中的二手交易");
        Integer listings = db.queryForObject("SELECT COUNT(*) FROM listing WHERE seller_id=? AND status IN ('PENDING','ON_SALE')",
                Integer.class, user);
        if (listings != null && listings > 0) out.add("还有 " + listings + " 件在售或审核中的商品，请先下架");
        Integer errands = db.queryForObject("""
            SELECT COUNT(*) FROM errand_task WHERE (requester_id=? OR runner_id=?) AND state IN ('OPEN','ACCEPTED','PICKED_UP')
            """, Integer.class, user, user);
        if (errands != null && errands > 0) out.add("还有 " + errands + " 个未完成的跑腿");
        return out;
    }

    record DeletionForm(String password, String wechatCode, String confirm) {}

    Summary requestDeletion(long user, String keepSid, DeletionForm form) {
        var a = require(user);
        if (form == null || !"注销".equals(form.confirm())) throw new ResponseStatusException(BAD_REQUEST, "请输入“注销”确认");
        prove(a, new Proof(form.password(), form.wechatCode()));
        if (a.deleteAfter() != null) return summary(user);
        var blockers = deletionBlockers(user);
        if (!blockers.isEmpty()) throw new ResponseStatusException(CONFLICT, "暂时不能注销：" + String.join("；", blockers));
        tx.executeWithoutResult(s -> {
            db.update("""
                UPDATE student_account SET delete_after=TIMESTAMPADD(DAY,?,UTC_TIMESTAMP(3))
                WHERE user_id=? AND state='ACTIVE' AND delete_after IS NULL""", DELETION_COOLING.toDays(), user);
            securityNotice(user, "已申请注销账号", DELETION_COOLING.toDays() + " 天后账号资料将被永久清除，期间登录后可随时撤销。", null);
        });
        sessions.revokeAll(user, keepSid);
        alertMail(user, "星集账号注销申请", "你的星集账号 " + a.username() + " 已申请注销，" + DELETION_COOLING.toDays()
            + " 天后资料将被永久清除。期间登录星集，在“账号与安全”中可以撤销。");
        return summary(user);
    }

    Summary cancelDeletion(long user) {
        require(user);
        tx.executeWithoutResult(s -> {
            if (db.update("UPDATE student_account SET delete_after=NULL WHERE user_id=? AND state='ACTIVE' AND delete_after IS NOT NULL", user) == 1)
                securityNotice(user, "已撤销注销申请", "账号恢复正常使用。", null);
        });
        return summary(user);
    }
}
