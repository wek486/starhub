package com.starhub.core;

import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** V0.24 account center against H2 (MySQL mode) with in-memory stand-ins for Redis, mail and WeChat. */
class AccountsTest {
    static JdbcTemplate db;
    static Accounts accounts;
    static AccountAdmin admin;
    static LoginAudit audit;
    static BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    static final List<Long> revoked = new CopyOnWriteArrayList<>();
    static final Map<String, String> codes = new ConcurrentHashMap<>();
    static final BlockingQueue<String[]> mails = new LinkedBlockingQueue<>();
    static StudentMapper users;
    static WechatAccounts wechatAccounts;

    static int status(Runnable r) {
        return assertThrows(ResponseStatusException.class, r::run).getStatusCode().value();
    }

    @BeforeAll static void setUp() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:accounts;MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        db.execute("CREATE ALIAS UTC_TIMESTAMP FOR 'com.starhub.core.WechatTest.now'");
        for (var ddl : Files.readString(Path.of("../../infra/schema.sql")).split(";"))
            if (ddl.strip().matches("(?s)CREATE TABLE IF NOT EXISTS (campus|app_user|student_account)\\b.*")) db.execute(ddl);
        db.execute("ALTER TABLE student_account ADD COLUMN state VARCHAR(10) NOT NULL DEFAULT 'ACTIVE'");
        db.execute("ALTER TABLE student_account ADD COLUMN password_set BOOLEAN NOT NULL DEFAULT TRUE");
        db.execute("ALTER TABLE student_account ADD COLUMN password_changed_at DATETIME(3) NULL");
        db.execute("ALTER TABLE student_account ADD COLUMN disabled_reason VARCHAR(100) NOT NULL DEFAULT ''");
        db.execute("ALTER TABLE student_account ADD COLUMN delete_after DATETIME(3) NULL");
        for (String file : List.of("v14", "v23", "v24"))
            for (var ddl : Files.readString(Path.of("../../infra/" + file + ".sql")).split(";")) {
                String d = ddl.strip().replaceAll("(?m)^--.*$", "").strip();
                // H2 evaluates these CHECKs differently; the integration test runs them on real MySQL.
                if (d.startsWith("CREATE TABLE")) db.execute(d.replace(" CHARACTER SET ascii COLLATE ascii_bin", "")
                        .replaceAll("--[^\n]*", "").replaceAll("(?m)^\\s*CONSTRAINT ck_\\w+ CHECK .*\\R", ""));
            }
        db.execute("CREATE TABLE media_object(id CHAR(32) PRIMARY KEY, owner_id BIGINT NOT NULL, storage VARCHAR(12) NOT NULL)");
        db.execute("CREATE TABLE listing(id BIGINT PRIMARY KEY, campus_id BIGINT, seller_id BIGINT, title VARCHAR(120), price_cent BIGINT, status VARCHAR(20), published_at DATETIME)");
        db.execute("CREATE TABLE listing_image(listing_id BIGINT, position INT, object_key CHAR(32))");
        db.execute("CREATE TABLE trade_order(id BIGINT PRIMARY KEY, buyer_id BIGINT, seller_id BIGINT, state VARCHAR(20))");
        db.execute("CREATE TABLE errand_task(id BIGINT PRIMARY KEY, requester_id BIGINT, runner_id BIGINT, state VARCHAR(20))");
        db.update("INSERT INTO campus VALUES(1,'湖畔校区'),(2,'松林校区')");
        db.update("INSERT INTO app_user VALUES(1,1),(2,1),(3,2),(4,1)");
        String hash = encoder.encode("Old-pass1");
        for (long id = 1; id <= 3; id++)
            db.update("INSERT INTO student_account(user_id,username,password_hash) VALUES(?,?,?)", id, "student" + id, hash);
        // A WeChat-created account: no usable password, bound to identity "test-user-w".
        db.update("INSERT INTO student_account(user_id,username,password_hash,password_set) VALUES(4,'wx_abc',?,FALSE)", encoder.encode("random"));

        var tx = new DataSourceTransactionManager(ds);
        users = new StudentMapper() {
            public Account find(String username) { return one(SELECT + " WHERE a.username=?", username); }
            public Account byId(long id) { return one(SELECT + " WHERE a.user_id=?", id); }
            public void seed(long id, String username, String hash) { throw new UnsupportedOperationException(); }
            Account one(String sql, Object arg) {
                var rows = db.query(sql, (rs, n) -> new Account(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                        rs.getString(5), rs.getString(6), rs.getBoolean(7), rs.getString(8), rs.getObject(9, LocalDateTime.class)), arg);
                return rows.isEmpty() ? null : rows.getFirst();
            }
        };
        var sessions = new SessionStore(new StringRedisTemplate(), "k".repeat(32)) {
            @Override void throttle(String username) {}
            @Override int revokeAll(long user, String keep) { revoked.add(user); return 0; }
            @Override List<Device> devices(StudentSession caller) { return List.of(); }
        };
        var emailCodes = new EmailCodes(new StringRedisTemplate()) {
            @Override String issue(String purpose, long user, String email) {
                String code = String.format("%06d", new Random().nextInt(1_000_000));
                codes.put(purpose + ":" + user, email + "|" + code);
                return code;
            }
            @Override void cancel(String purpose, long user) { codes.remove(purpose + ":" + user); }
            @Override String verify(String purpose, long user, String code, String expected) {
                String v = codes.get(purpose + ":" + user);
                if (v == null || !v.endsWith("|" + code) || (expected != null && !v.startsWith(expected + "|")))
                    throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "验证码错误或已过期");
                codes.remove(purpose + ":" + user);
                return v.substring(0, v.indexOf('|'));
            }
        };
        var mail = new SecurityMail("smtp.test", 465, "u", "p", "noreply@test", true) {
            @Override protected void deliver(String to, String subject, String text) { mails.add(new String[]{to, subject, text}); }
        };
        var wechat = new WechatExchange("wx-test", "secret", new ObjectMapper()) {
            @Override String exchange(String code) { return identity("{\"openid\":\"test-user-" + code.charAt(0) + "\"}"); }
        };
        wechatAccounts = new WechatAccounts(db, tx, encoder);
        wechatAccounts.bind(4, wechat.exchange("w-1"));
        var notices = new NoticeCenter(db);
        accounts = new Accounts(db, tx, encoder, users, sessions, notices, wechat, wechatAccounts, emailCodes, mail);
        admin = new AccountAdmin(db, tx, sessions, notices, accounts, encoder);
        audit = new LoginAudit(db, notices, mail);
    }

    @Test void passwordAndUsernamePolicy() {
        assertNotNull(Accounts.passwordProblem("short1", "u"));
        assertNotNull(Accounts.passwordProblem("onlyletters", "u"));
        assertNotNull(Accounts.passwordProblem("12345678", "u"));
        assertNotNull(Accounts.passwordProblem(" padded12", "u"));
        assertNotNull(Accounts.passwordProblem("Student1-pass", "student1"));
        assertNull(Accounts.passwordProblem("campus2026", "student1"));
        assertNull(Accounts.passwordProblem("星集-密码-好记", "student1"));
        assertNull(Accounts.usernameProblem("lin_2026"));
        for (String bad : List.of("ab", "1abc", "wx_name", "del_x1", "administrator", "名字abc", "a".repeat(33)))
            assertNotNull(Accounts.usernameProblem(bad), bad);
    }

    @Test void unusualSignInNeedsNewDeviceAndNewNetwork() {
        var seen = List.of(new LoginAudit.Seen("电脑 · Edge", "10.1.*.*"));
        assertEquals("NEW_DEVICE", LoginAudit.risk(List.of(), 0, "电脑 · Edge", "10.1.*.*"));
        assertEquals("", LoginAudit.risk(seen, 0, "电脑 · Edge", "36.2.*.*"));
        assertEquals("NEW_DEVICE", LoginAudit.risk(seen, 0, "手机网页", "10.1.*.*"));
        assertEquals("UNUSUAL", LoginAudit.risk(seen, 0, "手机网页", "36.2.*.*"));
        assertEquals("UNUSUAL", LoginAudit.risk(seen, 5, "电脑 · Edge", "10.1.*.*"));
        assertEquals("NEW_DEVICE", LoginAudit.risk(seen, 0, "手机网页", ""), "unknown network is not evidence");
        assertEquals("10.1.*.*", ClientNetwork.mask("10.1.2.3"));
        assertEquals("2408:8207:1234:*", ClientNetwork.mask("2408:8207:1234:5:6:7:8:9"));
        assertEquals("", ClientNetwork.mask("not-an-ip"));
    }

    @Test void loginHistoryRaisesOneUnusualAlertWithEmail() throws Exception {
        db.update("INSERT INTO user_email(user_id,email,verified_at) VALUES(2,'s2@campus.edu',UTC_TIMESTAMP(3))");
        assertEquals("NEW_DEVICE", audit.succeeded(2, "sid-1", "PASSWORD", "电脑 · Edge", "10.1.*.*"));
        assertEquals("", audit.succeeded(2, "sid-2", "PASSWORD", "电脑 · Edge", "36.2.*.*"));
        assertEquals("UNUSUAL", audit.succeeded(2, "sid-3", "PASSWORD", "手机网页", "61.9.*.*"));
        audit.failed(2, "PASSWORD", "手机网页", "61.9.*.*", "BAD_PASSWORD");
        var titles = db.queryForList("SELECT title FROM user_notice WHERE user_id=2 AND kind='SECURITY' ORDER BY id", String.class);
        assertEquals(List.of("账号在新设备登录", "异常登录提醒"), titles);
        String[] alert;
        do alert = mails.poll(5, TimeUnit.SECONDS); while (alert != null && !alert[1].equals("星集异常登录提醒"));
        assertNotNull(alert);
        assertEquals("s2@campus.edu", alert[0]);
        assertTrue(alert[2].contains("手机网页") && alert[2].contains("61.9.*.*"));
        var page = audit.page(2, null, 2);
        assertEquals(2, page.items().size());
        assertFalse(page.items().getFirst().success());
        assertEquals("UNUSUAL", page.items().get(1).risk());
        assertEquals(2, audit.page(2, page.nextBefore(), 10).items().size());
        assertEquals(400, status(() -> audit.page(2, null, 51)));
    }

    @Test void profilePrivacyAndHomepage() {
        db.update("INSERT INTO media_object VALUES('" + "a".repeat(32) + "',1,'local'),('" + "b".repeat(32) + "',2,'local')");
        db.update("INSERT INTO listing VALUES(901,1,1,'台灯',2500,'ON_SALE',NOW()),(902,1,1,'草稿',100,'DRAFT',NOW())");
        var s = accounts.updateProfile(1, new Accounts.ProfileForm(" 小林 ", "大二\n喜欢摄影", "FEMALE", "a".repeat(32)));
        assertEquals("小林", s.nickname());
        assertEquals("a".repeat(32), s.avatar());
        assertEquals(400, status(() -> accounts.updateProfile(1, new Accounts.ProfileForm("x", "", "UNKNOWN", "b".repeat(32)))),
                "someone else's picture");
        assertEquals(400, status(() -> accounts.updateProfile(1, new Accounts.ProfileForm("a\nb", "", "UNKNOWN", null))));
        assertEquals(400, status(() -> accounts.updateProfile(1, new Accounts.ProfileForm("x".repeat(21), "", "UNKNOWN", null))));
        assertEquals(400, status(() -> accounts.updateProfile(1, new Accounts.ProfileForm("x", "", "ROBOT", null))));

        // Default visibility CAMPUS: same campus sees everything, the other campus a limited card.
        var near = accounts.homepage(2, 1);
        assertFalse(near.limited());
        assertEquals("大二\n喜欢摄影", near.bio());
        assertEquals("UNKNOWN", near.gender(), "gender hidden by default");
        assertEquals(List.of("901"), near.listings().stream().map(Accounts.ListingCard::id).toList());
        var far = accounts.homepage(3, 1);
        assertTrue(far.limited());
        assertEquals("", far.bio());
        assertTrue(far.listings().isEmpty());

        accounts.updatePrivacy(1, new Accounts.Privacy("PRIVATE", false, true, true));
        assertTrue(accounts.homepage(2, 1).limited());
        assertEquals("FEMALE", accounts.homepage(1, 1).gender(), "the owner always sees everything");
        accounts.updatePrivacy(1, new Accounts.Privacy("PUBLIC", false, true, true));
        var open = accounts.homepage(3, 1);
        assertFalse(open.limited());
        assertEquals("FEMALE", open.gender());
        assertTrue(open.listings().isEmpty(), "listings stay on their campus and are hidden by choice");
        assertEquals(400, status(() -> accounts.updatePrivacy(1, new Accounts.Privacy("FRIENDS", true, true, true))));
        assertEquals(404, status(() -> accounts.homepage(1, 999)));
    }

    @Test void blockListHidesHomepageAndIsIdempotent() {
        accounts.block(3, 2);
        accounts.block(3, 2);
        assertEquals(1, accounts.blockList(3).size());
        assertTrue(accounts.blockedBetween(2, 3));
        assertTrue(accounts.blockedBetween(3, 2));
        assertEquals(404, status(() -> accounts.homepage(2, 3)), "the blocked user cannot open the homepage");
        accounts.updatePrivacy(2, new Accounts.Privacy("PUBLIC", true, false, true));
        assertTrue(accounts.homepage(3, 2).blockedByMe());
        assertEquals(400, status(() -> accounts.block(3, 3)));
        assertEquals(404, status(() -> accounts.block(3, 999)));
        accounts.unblock(3, 2);
        assertFalse(accounts.blockedBetween(2, 3));
        assertTrue(accounts.blockList(3).isEmpty());
    }

    @Test void wechatAccountSetsCredentialsThenCanUnbind() {
        var before = accounts.summary(4);
        assertFalse(before.passwordSet());
        assertTrue(before.usernameEditable());
        assertTrue(before.wechat().bound());
        assertEquals(409, status(() -> accounts.unbindWechat(4, new Accounts.Proof("x", null))), "no password yet");
        assertEquals(403, status(() -> accounts.changePassword(4, "s", new Accounts.PasswordForm("guess", null, "campus2026", null))));
        assertEquals(403, status(() -> accounts.changePassword(4, "s", new Accounts.PasswordForm(null, "x-1", "campus2026", null))),
                "a WeChat that is not bound to this account");
        assertEquals(400, status(() -> accounts.changePassword(4, "s", new Accounts.PasswordForm(null, "w-2", "campus2026", "wx_new"))));
        assertEquals(409, status(() -> accounts.changePassword(4, "s", new Accounts.PasswordForm(null, "w-3", "campus2026", "student1"))));
        revoked.clear();
        var after = accounts.changePassword(4, "s", new Accounts.PasswordForm(null, "w-4", "campus2026", "lin_2026"));
        assertTrue(after.passwordSet());
        assertEquals("lin_2026", after.username());
        assertFalse(after.usernameEditable());
        assertEquals(List.of(4L), revoked);
        assertTrue(encoder.matches("campus2026", users.find("lin_2026").passwordHash()));
        assertEquals(403, status(() -> accounts.changePassword(4, "s", new Accounts.PasswordForm("wrong", null, "campus2027", null))));
        accounts.changePassword(4, "s", new Accounts.PasswordForm("campus2026", null, "campus2027", null));
        var unbound = accounts.unbindWechat(4, new Accounts.Proof("campus2027", null));
        assertFalse(unbound.wechat().bound());
        var titles = db.queryForList("SELECT title FROM user_notice WHERE user_id=4 ORDER BY id", String.class);
        assertEquals(List.of("已设置登录密码", "登录密码已修改", "已解绑微信"), titles);
    }

    @Test void emailBindingAndPasswordReset() throws Exception {
        assertEquals(400, status(() -> accounts.emailCode(3, new Accounts.EmailRequest("bad@", "Old-pass1", null))));
        assertEquals(403, status(() -> accounts.emailCode(3, new Accounts.EmailRequest("s3@campus.edu", "nope", null))));
        mails.clear();
        var sent = accounts.emailCode(3, new Accounts.EmailRequest(" S3@Campus.edu ", "Old-pass1", null));
        assertEquals("s*@campus.edu", sent.sentTo());
        String[] mail = mails.poll(1, TimeUnit.SECONDS);
        assertEquals("s3@campus.edu", mail[0]);
        String code = codes.get("bind:3").split("\\|")[1];
        assertTrue(mail[2].contains(code));
        assertEquals(400, status(() -> accounts.emailVerify(3, new Accounts.Code("000000".equals(code) ? "111111" : "000000"))));
        var s = accounts.emailVerify(3, new Accounts.Code(code));
        assertEquals("s*@campus.edu", s.email().address());
        assertEquals(409, status(() -> accounts.emailCode(1, new Accounts.EmailRequest("s3@campus.edu", "Old-pass1", null))),
                "one address, one account");

        // Forgot password: a wrong pair sends nothing; the right pair sends a code by mail.
        mails.clear();
        accounts.forgot(new Accounts.Forgot("student3", "other@campus.edu"));
        accounts.forgot(new Accounts.Forgot("nobody", "s3@campus.edu"));
        assertNull(mails.poll(300, TimeUnit.MILLISECONDS));
        accounts.forgot(new Accounts.Forgot("student3", "s3@campus.edu"));
        assertNotNull(mails.poll(5, TimeUnit.SECONDS));
        String reset = codes.get("reset:3").split("\\|")[1];
        assertEquals(400, status(() -> accounts.reset(new Accounts.Reset("student3", "s3@campus.edu", reset, "short"))));
        assertEquals(400, status(() -> accounts.reset(new Accounts.Reset("student3", "other@campus.edu", reset, "campus2026"))));
        revoked.clear();
        accounts.reset(new Accounts.Reset("student3", "s3@campus.edu", reset, "campus2026"));
        assertEquals(List.of(3L), revoked, "every device signed out");
        assertTrue(encoder.matches("campus2026", users.byId(3).passwordHash()));
        assertEquals(400, status(() -> accounts.reset(new Accounts.Reset("student3", "s3@campus.edu", reset, "campus2027"))),
                "a code works once");
        accounts.emailRemove(3, new Accounts.Proof("campus2026", null));
        assertNull(accounts.summary(3).email());
    }

    @Test void deletionWaitsForOpenBusinessThenAnonymizes() {
        db.update("INSERT INTO app_user VALUES(7,1)");
        db.update("INSERT INTO student_account(user_id,username,password_hash) VALUES(7,'leaver',?)", encoder.encode("Leave-me1"));
        db.update("INSERT INTO listing VALUES(970,1,7,'旧书',100,'ON_SALE',NOW())");
        db.update("INSERT INTO user_email(user_id,email,verified_at) VALUES(7,'leaver@campus.edu',UTC_TIMESTAMP(3))");
        db.update("INSERT INTO user_block(user_id,blocked_id,created_at) VALUES(1,7,UTC_TIMESTAMP(3))");
        assertEquals(400, status(() -> accounts.requestDeletion(7, "s", new Accounts.DeletionForm("Leave-me1", null, "删除"))));
        assertEquals(409, status(() -> accounts.requestDeletion(7, "s", new Accounts.DeletionForm("Leave-me1", null, "注销"))));
        db.update("UPDATE listing SET status='DRAFT' WHERE id=970");
        var pending = accounts.requestDeletion(7, "s", new Accounts.DeletionForm("Leave-me1", null, "注销"));
        assertNotNull(pending.deleteAfter());
        assertEquals(0, admin.finishDeletions(), "still cooling off");
        accounts.cancelDeletion(7);
        assertNull(accounts.summary(7).deleteAfter());
        accounts.requestDeletion(7, "s", new Accounts.DeletionForm("Leave-me1", null, "注销"));
        db.update("UPDATE student_account SET delete_after=TIMESTAMPADD(DAY,-1,NOW()) WHERE user_id=7");
        revoked.clear();
        assertEquals(1, admin.finishDeletions());
        assertEquals(List.of(7L), revoked);
        var gone = users.byId(7);
        assertEquals("DELETED", gone.state());
        assertEquals("del_7", gone.username());
        assertNull(users.find("leaver"), "the name is free again");
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM user_email WHERE user_id=7", Integer.class));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM user_block WHERE blocked_id=7", Integer.class));
        assertEquals(401, status(() -> accounts.summary(7)));
        assertEquals(404, status(() -> accounts.homepage(1, 7)));
    }

    @Test void platformDisableEnableAndAudit() {
        db.update("INSERT INTO app_user VALUES(8,2)");
        db.update("INSERT INTO student_account(user_id,username,password_hash) VALUES(8,'spammer',?)", encoder.encode("x"));
        assertEquals(400, status(() -> admin.disable(8, 100, new AccountAdmin.Action("x"))));
        revoked.clear();
        var d = admin.disable(8, 100, new AccountAdmin.Action("发布违规广告"));
        assertEquals("DISABLED", d.account().state());
        assertEquals("发布违规广告", d.disabledReason());
        assertEquals(List.of(8L), revoked);
        assertEquals(401, status(() -> accounts.summary(8)));
        assertEquals(409, status(() -> admin.disable(8, 100, new AccountAdmin.Action("再次停用"))));
        assertEquals("ACTIVE", admin.enable(8, 101, new AccountAdmin.Action("申诉通过")).account().state());
        var audits = admin.detail(8).audits();
        assertEquals(List.of("ENABLE", "DISABLE"), audits.stream().map(AccountAdmin.Audit::action).toList());
        assertEquals("101", audits.getFirst().operatorId());
        var page = admin.list("spam", null, 1, 20);
        assertEquals(1, page.total());
        assertEquals("spammer", page.items().getFirst().username());
        assertEquals(1, admin.list("8", "ACTIVE", 1, 20).total());
        assertEquals(400, status(() -> admin.list(null, "LOST", 1, 20)));
        assertEquals(409, status(() -> admin.unbindWechat(8, 100, new AccountAdmin.Action("未绑定的账号"))));
    }
}
