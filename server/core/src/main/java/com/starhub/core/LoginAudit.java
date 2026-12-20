package com.starhub.core;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.BAD_REQUEST;

/**
 * V0.24 sign-in history and unusual sign-in alerts. Every attempt on an existing account is recorded
 * (method, device name, masked network). A success is compared with the last 90 days of successful
 * sign-ins: a device seen before is quiet, a new device leaves the usual notice, and a new device on
 * a new network (or a success after a burst of wrong passwords) is "unusual": a stronger notice plus
 * an email to the verified address. Recording is best effort and never fails a sign-in.
 */
@Service
class LoginAudit {
    private static final Logger log = LoggerFactory.getLogger(LoginAudit.class);
    static final int FAILURE_BURST = 5;
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private final JdbcTemplate db;
    private final NoticeCenter notices;
    private final SecurityMail mail;

    LoginAudit(JdbcTemplate db, NoticeCenter notices, SecurityMail mail) {
        this.db = db;
        this.notices = notices;
        this.mail = mail;
    }

    record Seen(String device, String network) {}
    record Entry(String id, String method, String device, String network, boolean success, String reason, String risk,
                 Instant at) {}
    record Page(List<Entry> items, String nextBefore) {}

    /** "" = known device, NEW_DEVICE, UNUSUAL. A first-ever sign-in is NEW_DEVICE. */
    static String risk(List<Seen> recent, int recentFailures, String device, String network) {
        if (recent.isEmpty()) return "NEW_DEVICE";
        boolean knownDevice = recent.stream().anyMatch(s -> s.device().equals(device));
        boolean knownNetwork = network.isEmpty() || recent.stream().anyMatch(s -> s.network().equals(network));
        if (recentFailures >= FAILURE_BURST) return "UNUSUAL";
        if (!knownDevice && !knownNetwork) return "UNUSUAL";
        return knownDevice ? "" : "NEW_DEVICE";
    }

    private void insert(long user, String method, String device, String network, boolean success, String reason, String risk) {
        db.update("""
            INSERT INTO login_history(user_id,method,device,network,success,reason,risk,created_at)
            VALUES(?,?,?,?,?,?,?,UTC_TIMESTAMP(3))
            """, user, method, NoticeCenter.cut(device, 40), network, success, reason, risk);
    }

    void failed(long user, String method, String device, String network, String reason) {
        try { insert(user, method, device, network, false, reason, ""); }
        catch (DataAccessException e) { log.warn("login failure not recorded: {}", e.getClass().getSimpleName()); }
    }

    /** Records a successful sign-in and raises the matching notice / alert. Returns the risk. */
    String succeeded(long user, String sid, String method, String device, String network) {
        String risk = "";
        try {
            List<Seen> recent = db.query("""
                SELECT device,network FROM login_history WHERE user_id=? AND success=TRUE
                  AND created_at>=TIMESTAMPADD(DAY,-90,UTC_TIMESTAMP(3)) ORDER BY id DESC LIMIT 200
                """, (rs, n) -> new Seen(rs.getString(1), rs.getString(2)), user);
            // Wrong passwords in the last 15 minutes since the previous successful sign-in.
            Integer failures = db.queryForObject("""
                SELECT COUNT(*) FROM login_history WHERE user_id=? AND success=FALSE AND reason='BAD_PASSWORD'
                  AND created_at>=TIMESTAMPADD(MINUTE,-15,UTC_TIMESTAMP(3))
                  AND id>COALESCE((SELECT MAX(h.id) FROM login_history h WHERE h.user_id=? AND h.success=TRUE),0)
                """, Integer.class, user, user);
            risk = risk(recent, failures == null ? 0 : failures, NoticeCenter.cut(device, 40), network);
            insert(user, method, device, network, true, "", risk);
        } catch (DataAccessException e) {
            log.warn("login not recorded: {}", e.getClass().getSimpleName());
        }
        boolean scanned = "QR".equals(method);
        try {
            if ("UNUSUAL".equals(risk))
                notices.add(user, "SECURITY", "异常登录提醒",
                    NoticeCenter.cut(device, 30) + "（网络 " + (network.isEmpty() ? "未知" : network) + "）登录了你的账号，"
                        + "设备和网络都是第一次出现。如果不是你本人，请立即修改密码并移除该设备。", "devices", "login:" + sid);
            else if (scanned || "NEW_DEVICE".equals(risk))
                notices.add(user, "SECURITY", scanned ? "扫码登录了新设备" : "账号在新设备登录",
                    NoticeCenter.cut(device, 40) + (scanned ? " 已通过手机确认登录。" : " 已登录。") + "如果不是你本人，请在“登录设备”里移除它。",
                    "devices", "login:" + sid);
        } catch (DataAccessException e) {
            log.warn("sign-in notice not written: {}", e.getClass().getSimpleName());
        }
        if ("UNUSUAL".equals(risk)) alert(user, device, network);
        return risk;
    }

    private void alert(long user, String device, String network) {
        try {
            var rows = db.queryForList("""
                SELECT e.email,a.username FROM user_email e JOIN student_account a ON a.user_id=e.user_id
                LEFT JOIN user_profile p ON p.user_id=e.user_id
                WHERE e.user_id=? AND COALESCE(p.login_alert_email,TRUE)=TRUE
                """, user);
            if (rows.isEmpty()) return;
            String when = LocalDateTime.now(ZoneId.of("Asia/Shanghai")).format(WHEN);
            mail.sendLater((String) rows.getFirst().get("email"), "星集异常登录提醒",
                "你的星集账号 " + rows.getFirst().get("username") + " 于 " + when + "（北京时间）在“" + NoticeCenter.cut(device, 40)
                    + "”登录，网络 " + (network.isEmpty() ? "未知" : network) + "。\n\n设备和网络都是第一次出现。"
                    + "如果不是你本人，请立即修改密码，并在“账号与安全 → 登录设备”中移除该设备。\n\n—— 星集 StarHub");
        } catch (DataAccessException e) {
            log.warn("sign-in alert skipped: {}", e.getClass().getSimpleName());
        }
    }

    Page page(long user, String before, Integer limitParam) {
        int limit = limitParam == null ? 20 : limitParam;
        if (limit < 1 || limit > 50) throw new ResponseStatusException(BAD_REQUEST, "limit 应在 1～50 之间");
        long cursor = before == null || before.isBlank() ? Long.MAX_VALUE : NoticeCenter.id(before, "before");
        List<Entry> rows = db.query("""
            SELECT id,method,device,network,success,reason,risk,created_at FROM login_history
            WHERE user_id=? AND id<? ORDER BY id DESC LIMIT ?
            """, (rs, n) -> new Entry(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBoolean(5),
                rs.getString(6), rs.getString(7), rs.getObject(8, LocalDateTime.class).toInstant(ZoneOffset.UTC)),
            user, cursor, limit + 1);
        String next = rows.size() > limit ? rows.get(limit - 1).id() : null;
        return new Page(rows.size() > limit ? rows.subList(0, limit) : rows, next);
    }
}
