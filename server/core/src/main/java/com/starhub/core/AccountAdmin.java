package com.starhub.core;

import java.security.SecureRandom;
import java.time.*;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * V0.24 platform side of the account center (RuoYi through /internal/admin) and the job that
 * finishes self-service deletions. Every platform action is written to account_audit with the
 * RuoYi operator id and a reason, and the student gets a SECURITY notice.
 */
@Service
class AccountAdmin {
    private static final Logger log = LoggerFactory.getLogger(AccountAdmin.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final SessionStore sessions;
    private final NoticeCenter notices;
    private final Accounts accounts;
    private final BCryptPasswordEncoder passwords;
    private final SecureRandom random = new SecureRandom();

    AccountAdmin(JdbcTemplate db, PlatformTransactionManager manager, SessionStore sessions, NoticeCenter notices,
                 Accounts accounts, BCryptPasswordEncoder passwords) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.sessions = sessions;
        this.notices = notices;
        this.accounts = accounts;
        this.passwords = passwords;
    }

    record Row(String id, String username, String nickname, long campusId, String campusName, String state,
               boolean passwordSet, boolean wechatBound, String email, Instant deleteAfter, Instant lastLoginAt) {}
    record Page(List<Row> items, long total) {}
    record Audit(String action, String reason, String operatorId, Instant at) {}
    record Detail(Row account, String bio, String disabledReason, List<LoginAudit.Entry> logins,
                  List<SessionStore.Device> devices, List<Audit> audits, int blocks) {}
    record Action(String reason) {}

    private static final String ROW = """
        SELECT a.user_id,a.username,COALESCE(p.nickname,''),u.campus_id,c.name,a.state,a.password_set,
          w.user_id IS NOT NULL,e.email,a.delete_after,
          (SELECT MAX(h.created_at) FROM login_history h WHERE h.user_id=a.user_id AND h.success=TRUE)
        FROM student_account a JOIN app_user u ON u.id=a.user_id JOIN campus c ON c.id=u.campus_id
        LEFT JOIN user_profile p ON p.user_id=a.user_id LEFT JOIN wechat_identity w ON w.user_id=a.user_id
        LEFT JOIN user_email e ON e.user_id=a.user_id
        """;

    private Row row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5), rs.getString(6),
                rs.getBoolean(7), rs.getBoolean(8), EmailCodes.mask(rs.getString(9)),
                Accounts.utc(rs.getObject(10, LocalDateTime.class)), Accounts.utc(rs.getObject(11, LocalDateTime.class)));
    }

    Page list(String q, String state, int page, int size) {
        if (page < 1 || size < 1 || size > 100) throw new ResponseStatusException(BAD_REQUEST, "分页参数无效");
        if (state != null && !state.isBlank() && !Set.of("ACTIVE", "DISABLED", "DELETED", "DELETING").contains(state))
            throw new ResponseStatusException(BAD_REQUEST, "状态无效");
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if ("DELETING".equals(state)) where.append(" AND a.state='ACTIVE' AND a.delete_after IS NOT NULL");
        else if (state != null && !state.isBlank()) { where.append(" AND a.state=?"); args.add(state); }
        String term = q == null ? "" : q.strip();
        if (term.length() > 64) throw new ResponseStatusException(BAD_REQUEST, "关键词过长");
        if (!term.isEmpty()) {
            String like = term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            where.append(" AND (a.username LIKE ? OR p.nickname LIKE ? OR e.email=?");
            args.add(like); args.add(like); args.add(term.toLowerCase(Locale.ROOT));
            if (term.matches("[1-9][0-9]{0,17}")) { where.append(" OR a.user_id=?"); args.add(Long.parseLong(term)); }
            where.append(")");
        }
        String from = " FROM student_account a LEFT JOIN user_profile p ON p.user_id=a.user_id LEFT JOIN user_email e ON e.user_id=a.user_id";
        Long total = db.queryForObject("SELECT COUNT(*)" + from + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(size);
        pageArgs.add((page - 1) * size);
        List<Row> rows = db.query(ROW + where + " ORDER BY a.user_id LIMIT ? OFFSET ?", (rs, n) -> row(rs), pageArgs.toArray());
        return new Page(rows, total == null ? 0 : total);
    }

    Detail detail(long user) {
        var rows = db.query(ROW + " WHERE a.user_id=?", (rs, n) -> row(rs), user);
        if (rows.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "用户不存在");
        var extra = db.queryForMap("SELECT COALESCE(p.bio,'') AS bio,a.disabled_reason FROM student_account a " +
                "LEFT JOIN user_profile p ON p.user_id=a.user_id WHERE a.user_id=?", user);
        List<LoginAudit.Entry> logins = db.query("""
            SELECT id,method,device,network,success,reason,risk,created_at FROM login_history WHERE user_id=? ORDER BY id DESC LIMIT 20
            """, (rs, n) -> new LoginAudit.Entry(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBoolean(5),
                rs.getString(6), rs.getString(7), rs.getObject(8, LocalDateTime.class).toInstant(ZoneOffset.UTC)), user);
        List<Audit> audits = db.query("""
            SELECT action,reason,operator_id,created_at FROM account_audit WHERE user_id=? ORDER BY id DESC LIMIT 20
            """, (rs, n) -> new Audit(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getObject(4, LocalDateTime.class).toInstant(ZoneOffset.UTC)), user);
        Integer blocks = db.queryForObject("SELECT COUNT(*) FROM user_block WHERE user_id=?", Integer.class, user);
        return new Detail(rows.getFirst(), (String) extra.get("bio"), (String) extra.get("disabled_reason"), logins,
                sessions.devices(new StudentSession(user, "")), audits, blocks == null ? 0 : blocks);
    }

    private static String reason(Action a) {
        String r = a == null || a.reason() == null ? "" : a.reason().strip();
        if (r.codePointCount(0, r.length()) < 2 || r.codePointCount(0, r.length()) > 100)
            throw new ResponseStatusException(BAD_REQUEST, "请填写 2～100 字的处理原因");
        return r;
    }

    private void audit(long user, long operator, String action, String reason) {
        db.update("INSERT INTO account_audit(user_id,operator_id,action,reason,created_at) VALUES(?,?,?,?,UTC_TIMESTAMP(3))",
                user, operator, action, reason);
    }

    private void notice(long user, String title, String body) {
        notices.add(user, "SECURITY", title, body, "security", null);
    }

    private String state(long user) {
        var s = db.queryForList("SELECT state FROM student_account WHERE user_id=?", String.class, user);
        if (s.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "用户不存在");
        return s.getFirst();
    }

    Detail disable(long user, long operator, Action form) {
        String reason = reason(form);
        if (!"ACTIVE".equals(state(user))) throw new ResponseStatusException(CONFLICT, "只能停用正常状态的账号");
        tx.executeWithoutResult(s -> {
            if (db.update("UPDATE student_account SET state='DISABLED',disabled_reason=? WHERE user_id=? AND state='ACTIVE'",
                    NoticeCenter.cut(reason, 100), user) != 1) throw new ResponseStatusException(CONFLICT, "账号状态已变化，请刷新");
            audit(user, operator, "DISABLE", reason);
            notice(user, "账号已被平台停用", "原因：" + reason);
        });
        sessions.revokeAll(user, null);
        return detail(user);
    }

    Detail enable(long user, long operator, Action form) {
        String reason = reason(form);
        tx.executeWithoutResult(s -> {
            if (db.update("UPDATE student_account SET state='ACTIVE',disabled_reason='' WHERE user_id=? AND state='DISABLED'", user) != 1)
                throw new ResponseStatusException(CONFLICT, "只能恢复已停用的账号");
            audit(user, operator, "ENABLE", reason);
            notice(user, "账号已恢复使用", "说明：" + reason);
        });
        return detail(user);
    }

    Detail signOut(long user, long operator, Action form) {
        String reason = reason(form);
        state(user);
        tx.executeWithoutResult(s -> {
            audit(user, operator, "SIGN_OUT", reason);
            notice(user, "平台已让账号在所有设备退出", "原因：" + reason + "。请重新登录，如有疑问请修改密码。");
        });
        sessions.revokeAll(user, null);
        return detail(user);
    }

    Detail resetProfile(long user, long operator, Action form) {
        String reason = reason(form);
        state(user);
        tx.executeWithoutResult(s -> {
            db.update("UPDATE user_profile SET nickname='',bio='',avatar_id=NULL,updated_at=UTC_TIMESTAMP(3) WHERE user_id=?", user);
            audit(user, operator, "RESET_PROFILE", reason);
            notice(user, "个人资料已被平台重置", "昵称、头像和简介已清空。原因：" + reason);
        });
        return detail(user);
    }

    Detail unbindWechat(long user, long operator, Action form) {
        String reason = reason(form);
        state(user);
        var a = db.queryForMap("SELECT a.password_set,(SELECT COUNT(*) FROM user_email e WHERE e.user_id=a.user_id) AS mails " +
                "FROM student_account a WHERE a.user_id=?", user);
        boolean passwordSet = a.get("password_set") instanceof Boolean b ? b : ((Number) a.get("password_set")).intValue() != 0;
        if (!passwordSet && ((Number) a.get("mails")).intValue() == 0)
            throw new ResponseStatusException(CONFLICT, "该账号没有密码也没有验证邮箱，解绑后将无法登录");
        tx.executeWithoutResult(s -> {
            if (db.update("DELETE FROM wechat_identity WHERE user_id=?", user) == 0)
                throw new ResponseStatusException(CONFLICT, "该账号未绑定微信");
            audit(user, operator, "UNBIND_WECHAT", reason);
            notice(user, "平台已解除微信绑定", "原因：" + reason + "。请使用账号密码登录或通过邮箱找回密码。");
        });
        return detail(user);
    }

    // ---- deletion job -------------------------------------------------------------------------

    /** Finishes deletions whose cooling-off period ended. Postpones one day while blockers remain. */
    @Scheduled(fixedDelayString = "${starhub.account.deletion-job-ms:600000}", initialDelayString = "${starhub.account.deletion-job-delay-ms:60000}")
    void deletionJob() {
        try { finishDeletions(); }
        catch (RuntimeException e) { log.warn("account deletion job failed: {}", e.getClass().getSimpleName()); }
    }

    int finishDeletions() {
        List<Long> due = db.queryForList("""
            SELECT user_id FROM student_account WHERE state='ACTIVE' AND delete_after IS NOT NULL AND delete_after<=UTC_TIMESTAMP(3)
            ORDER BY delete_after LIMIT 100""", Long.class);
        int done = 0;
        for (long user : due) {
            if (!accounts.deletionBlockers(user).isEmpty()) {
                tx.executeWithoutResult(s -> {
                    db.update("UPDATE student_account SET delete_after=TIMESTAMPADD(DAY,1,UTC_TIMESTAMP(3)) WHERE user_id=? AND state='ACTIVE'", user);
                    notice(user, "账号注销已顺延", "还有未完成的交易、在售商品或跑腿，处理完成后将自动注销。");
                });
                continue;
            }
            String hash = passwords.encode(UUID.randomUUID().toString());
            boolean finished = Boolean.TRUE.equals(tx.execute(s -> {
                if (db.update("""
                    UPDATE student_account SET username=?,password_hash=?,password_set=FALSE,state='DELETED',delete_after=NULL,disabled_reason=''
                    WHERE user_id=? AND state='ACTIVE' AND delete_after IS NOT NULL AND delete_after<=UTC_TIMESTAMP(3)
                    """, "del_" + Long.toString(user, 36), hash, user) != 1) return false;
                db.update("DELETE FROM user_profile WHERE user_id=?", user);
                db.update("DELETE FROM user_email WHERE user_id=?", user);
                db.update("DELETE FROM wechat_identity WHERE user_id=?", user);
                db.update("DELETE FROM user_block WHERE user_id=? OR blocked_id=?", user, user);
                db.update("DELETE FROM login_history WHERE user_id=?", user);
                return true;
            }));
            if (finished) {
                sessions.revokeAll(user, null);
                done++;
                log.info("account {} deleted after cooling-off", user);
            }
        }
        return done;
    }

    /** Keeps login history for 180 days. */
    @Scheduled(cron = "${starhub.account.history-cron:0 17 4 * * *}")
    void pruneHistory() {
        try {
            db.update("DELETE FROM login_history WHERE created_at<TIMESTAMPADD(DAY,-180,UTC_TIMESTAMP(3)) LIMIT 5000");
        } catch (RuntimeException e) {
            log.warn("login history prune failed: {}", e.getClass().getSimpleName());
        }
    }
}
