package com.starhub.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * V0.12 campus events: enrolment with a hard capacity and idempotent check-in.
 *
 * <p>Every enrolment change and every check-in locks the event row first and the enrolment row second,
 * so the counters on the event always equal the enrolment rows, the capacity is never exceeded however
 * many people press at once, and the two paths cannot deadlock. Enrolling or checking in twice returns
 * the existing record without touching the counters.
 */
@Service
public class CampusEvents {
    static final Duration CHECKIN_OPENS = Duration.ofMinutes(30);
    private final JdbcTemplate db;

    public CampusEvents(JdbcTemplate db) {
        this.db = db;
    }

    public record NewEvent(String title, String place, String detail, Instant startsAt, Instant endsAt, Integer capacity,
                           String coverId) {}
    public record CheckIn(String code) {}
    public record Event(String id, String campusId, String organizerId, String organizerName, String title,
                       String place, String detail, Instant startsAt, Instant endsAt, int capacity, int enrolled,
                       int checkedIn, String state, String checkinCode, String myState, Instant myCheckedInAt,
                       boolean organizer, Listing.Image cover) {}
    public record Attendee(String userId, String username, String state, Instant checkedInAt) {}
    record Snapshot(String state, int capacity, int enrolled, Instant startsAt, Instant endsAt, String code,
                    long organizer, String mine, Instant checkedInAt) {}

    private static Instant time(ResultSet rs, String c) throws SQLException {
        var t = rs.getObject(c, LocalDateTime.class);
        return t == null ? null : t.toInstant(ZoneOffset.UTC);
    }

    private static final String SELECT = """
        SELECT e.*,s.username,m.state my_state,m.checked_in_at my_checked_in_at
        FROM campus_event e JOIN student_account s ON s.user_id=e.organizer_id
        JOIN app_user u ON u.id=? AND u.campus_id=e.campus_id
        LEFT JOIN event_enrollment m ON m.event_id=e.id AND m.user_id=u.id
        """;

    private static Event map(ResultSet rs, long viewer) throws SQLException {
        boolean organizer = rs.getLong("organizer_id") == viewer;
        String cover = rs.getString("cover_id");
        return new Event(rs.getString("id"), rs.getString("campus_id"), rs.getString("organizer_id"),
                rs.getString("username"), rs.getString("title"), rs.getString("place"), rs.getString("detail"),
                time(rs, "starts_at"), time(rs, "ends_at"), rs.getInt("capacity"), rs.getInt("enrolled"),
                rs.getInt("checked_in"), rs.getString("state"), organizer ? rs.getString("checkin_code") : null,
                rs.getString("my_state"), time(rs, "my_checked_in_at"), organizer,
                cover == null ? null : Listing.Image.of(cover));
    }

    private Instant now() {
        return db.queryForObject("SELECT UTC_TIMESTAMP(3)", LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private static LocalDateTime utc(Instant t) {
        return LocalDateTime.ofInstant(t, ZoneOffset.UTC);
    }

    @Transactional
    public Event create(long user, String requestKey, NewEvent form) {
        Community.key(requestKey);
        if (form == null) throw new ResponseStatusException(BAD_REQUEST, "请填写活动信息");
        String title = Community.text(form.title(), "活动名称", 2, 60);
        String place = Community.text(form.place(), "地点", 2, 60);
        String detail = Community.text(form.detail(), "说明", 0, 500);
        if (form.startsAt() == null || form.endsAt() == null || form.capacity() == null)
            throw new ResponseStatusException(BAD_REQUEST, "请填写开始、结束时间和人数上限");
        if (!form.endsAt().isAfter(form.startsAt()) || Duration.between(form.startsAt(), form.endsAt()).toHours() > 24)
            throw new ResponseStatusException(BAD_REQUEST, "结束时间应晚于开始时间，且活动不超过 24 小时");
        if (form.startsAt().isBefore(now().plusSeconds(60)))
            throw new ResponseStatusException(BAD_REQUEST, "开始时间至少在 1 分钟之后");
        if (form.capacity() < 1 || form.capacity() > 2000)
            throw new ResponseStatusException(BAD_REQUEST, "人数上限应为 1～2000");
        String cover = form.coverId() == null || form.coverId().isBlank() ? null : form.coverId();
        if (cover != null && db.queryForObject("SELECT COUNT(*) FROM media_object WHERE id=? AND owner_id=?",
                Integer.class, cover, user) == 0)
            throw new ResponseStatusException(BAD_REQUEST, "封面图片不存在，请重新上传");
        long id = ThreadLocalRandom.current().nextLong(1_000_000, 9_000_000_000_000_000L);
        String code = String.format("%06d", ThreadLocalRandom.current().nextInt(1_000_000));
        db.update("""
            INSERT IGNORE INTO campus_event(id,campus_id,organizer_id,title,place,detail,starts_at,ends_at,capacity,
                                            state,checkin_code,cover_id,request_id,created_at,updated_at)
            SELECT ?,campus_id,id,?,?,?,?,?,?,'OPEN',?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3) FROM app_user WHERE id=?
            """, id, title, place, detail, utc(form.startsAt()), utc(form.endsAt()), form.capacity(), code, cover, requestKey, user);
        Event event = db.query(SELECT + " WHERE e.organizer_id=? AND e.request_id=?", (rs, n) -> map(rs, user),
                user, user, requestKey).getFirst();
        if (!event.title().equals(title)) throw new ResponseStatusException(CONFLICT, "同一请求编号不能用于不同活动");
        return event;
    }

    public List<Event> upcoming(long user) {
        return db.query(SELECT + """
            WHERE e.state='OPEN' AND e.ends_at>UTC_TIMESTAMP(3) ORDER BY e.starts_at,e.id LIMIT 50
            """, (rs, n) -> map(rs, user), user);
    }

    public List<Event> mine(long user) {
        return db.query(SELECT + """
            WHERE e.organizer_id=u.id OR m.user_id IS NOT NULL ORDER BY e.starts_at DESC,e.id DESC LIMIT 50
            """, (rs, n) -> map(rs, user), user);
    }

    public Event detail(long user, long id) {
        return db.query(SELECT + " WHERE e.id=?", (rs, n) -> map(rs, user), user, id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "活动不存在或不属于本校区"));
    }

    /** Locks the event row (campus checked), then reads this user's enrolment under the same lock. */
    private Snapshot lock(long user, long id) {
        var rows = db.query("""
            SELECT e.state,e.capacity,e.enrolled,e.starts_at,e.ends_at,e.checkin_code,e.organizer_id
            FROM campus_event e JOIN app_user u ON u.id=? AND u.campus_id=e.campus_id WHERE e.id=? FOR UPDATE OF e
            """, (rs, n) -> new Snapshot(rs.getString(1), rs.getInt(2), rs.getInt(3), time(rs, "starts_at"),
                time(rs, "ends_at"), rs.getString(6), rs.getLong(7), null, null), user, id);
        if (rows.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "活动不存在或不属于本校区");
        Snapshot e = rows.getFirst();
        var mine = db.query("SELECT state,checked_in_at FROM event_enrollment WHERE event_id=? AND user_id=? FOR UPDATE",
                (rs, n) -> new Object[]{rs.getString(1), time(rs, "checked_in_at")}, id, user);
        return mine.isEmpty() ? e : new Snapshot(e.state(), e.capacity(), e.enrolled(), e.startsAt(), e.endsAt(),
                e.code(), e.organizer(), (String) mine.getFirst()[0], (Instant) mine.getFirst()[1]);
    }

    @Transactional
    public Event enroll(long user, long id) {
        Snapshot e = lock(user, id);
        if ("ENROLLED".equals(e.mine())) return detail(user, id);               // repeat: no change
        if (e.organizer() == user) throw new ResponseStatusException(BAD_REQUEST, "组织者无需报名");
        if (!"OPEN".equals(e.state())) throw new ResponseStatusException(CONFLICT, "活动已取消");
        if (!now().isBefore(e.startsAt())) throw new ResponseStatusException(CONFLICT, "活动已开始，报名已截止");
        if (e.enrolled() >= e.capacity()) throw new ResponseStatusException(CONFLICT, "名额已满");
        db.update("""
            INSERT INTO event_enrollment(event_id,user_id,state,created_at,updated_at)
            VALUES(?,?,'ENROLLED',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
            ON DUPLICATE KEY UPDATE state='ENROLLED',updated_at=UTC_TIMESTAMP(3)
            """, id, user);
        db.update("UPDATE campus_event SET enrolled=enrolled+1,updated_at=UTC_TIMESTAMP(3) WHERE id=?", id);
        return detail(user, id);
    }

    @Transactional
    public Event cancel(long user, long id) {
        Snapshot e = lock(user, id);
        if (!"ENROLLED".equals(e.mine())) return detail(user, id);              // nothing to cancel: no change
        if (e.checkedInAt() != null) throw new ResponseStatusException(CONFLICT, "已签到，不能取消报名");
        if (!now().isBefore(e.startsAt())) throw new ResponseStatusException(CONFLICT, "活动已开始，不能取消报名");
        db.update("UPDATE event_enrollment SET state='CANCELLED',updated_at=UTC_TIMESTAMP(3) WHERE event_id=? AND user_id=?", id, user);
        db.update("UPDATE campus_event SET enrolled=enrolled-1,updated_at=UTC_TIMESTAMP(3) WHERE id=?", id);
        return detail(user, id);
    }

    @Transactional
    public Event checkIn(long user, long id, CheckIn form) {
        String code = form == null || form.code() == null ? "" : form.code().strip();
        if (!code.matches("[0-9]{6}")) throw new ResponseStatusException(BAD_REQUEST, "请输入 6 位签到码");
        Snapshot e = lock(user, id);
        if (!"ENROLLED".equals(e.mine())) throw new ResponseStatusException(FORBIDDEN, "报名后才能签到");
        if (e.checkedInAt() != null) return detail(user, id);                   // repeat: same time, no change
        Instant now = now();
        if (now.isBefore(e.startsAt().minus(CHECKIN_OPENS)) || now.isAfter(e.endsAt()))
            throw new ResponseStatusException(CONFLICT, "不在签到时间内（开始前 30 分钟至结束）");
        if (!java.security.MessageDigest.isEqual(code.getBytes(), e.code().getBytes()))
            throw new ResponseStatusException(BAD_REQUEST, "签到码不正确");
        db.update("UPDATE event_enrollment SET checked_in_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3) WHERE event_id=? AND user_id=?", id, user);
        db.update("UPDATE campus_event SET checked_in=checked_in+1,updated_at=UTC_TIMESTAMP(3) WHERE id=?", id);
        return detail(user, id);
    }

    public List<Attendee> roster(long user, long id) {
        Event e = detail(user, id);
        if (!e.organizer()) throw new ResponseStatusException(FORBIDDEN, "只有组织者可以查看名单");
        return db.query("""
            SELECT m.user_id,s.username,m.state,m.checked_in_at FROM event_enrollment m
            JOIN student_account s ON s.user_id=m.user_id WHERE m.event_id=? ORDER BY m.created_at,m.user_id
            """, (rs, n) -> new Attendee(rs.getString(1), rs.getString(2), rs.getString(3), time(rs, "checked_in_at")), id);
    }
}
