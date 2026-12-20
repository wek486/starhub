package com.starhub.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.springframework.http.HttpStatus.*;

/**
 * V0.11 campus errands (跑腿). The platform only records who carries what; the reward is settled
 * face to face, like second-hand trades.
 *
 * <p>Correctness rules:
 * <ul>
 * <li>Grab is one conditional UPDATE on {@code state='OPEN' AND epoch=?}: of any number of concurrent
 *     runners exactly one changes the row, the rest get 409.</li>
 * <li>Every (re)assignment increments {@code epoch}. Runner commands carry the epoch they were given, so a
 *     runner whose assignment was taken back by the timeout job cannot pick up or deliver any more, even if
 *     the same person grabs the errand again later.</li>
 * <li>A runner holds at most {@link #MAX_ACTIVE} active errands. Grabs by the same runner serialise on the
 *     runner row ({@code FOR UPDATE}); lock order is always runner row, then errand row.</li>
 * <li>Writes are idempotent per user and Idempotency-Key (table trade_request, shared with orders).</li>
 * </ul>
 */
@Service
public class Errands {
    static final int MAX_ACTIVE = 2;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final long openSeconds, pickupSeconds, deliverSeconds, confirmSeconds;

    private final NoticeCenter notices;
    private final DeliveryCodes codes;

    public Errands(JdbcTemplate db, ObjectMapper json, NoticeCenter notices,DeliveryCodes codes,
                   @Value("${starhub.errand.open-seconds:7200}") long openSeconds,
                   @Value("${starhub.errand.pickup-seconds:900}") long pickupSeconds,
                   @Value("${starhub.errand.deliver-seconds:3600}") long deliverSeconds,
                   @Value("${starhub.errand.confirm-seconds:86400}") long confirmSeconds) {
        this.db = db;
        this.json = json;
        this.notices = notices;
        this.codes = codes;
        this.openSeconds = openSeconds;
        this.pickupSeconds = pickupSeconds;
        this.deliverSeconds = deliverSeconds;
        this.confirmSeconds = confirmSeconds;
    }

    public record Post(String title, String pickup, String dropoff, String note, int rewardCent) {}
    public record Command(Integer epoch, String reason, String code) {}
    public record Apply(String intro) {}
    public record Review(Boolean approve, String reason) {}
    public record Errand(String id, String campusId, String requesterId, String runnerId, String title,
                         String pickup, String dropoff, String note, int rewardCent, String state, int epoch,
                         int reassigned, Instant deadlineAt, Instant createdAt, Instant updatedAt, String role,
                         boolean dining) {}
    public record Runner(String userId, String campusId, String intro, String state, String reviewReason,
                         Instant updatedAt, String username) {}
    public record Notice(long id, String errandId, String state, String message, String title,
                         boolean read, Instant createdAt) {}
    public record Notices(int unread, List<Notice> items) {}
    /** The decision for one command: new state, new runner (null keeps it), epoch bump, deadline seconds. */
    record Step(String state, boolean clearRunner, boolean bumpEpoch, long deadlineSeconds) {}

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(CONFLICT, "跑腿单状态已变化，请刷新后重试");
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(NOT_FOUND, "跑腿单不存在或不可见");
    }

    private static Instant time(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private static Errand map(ResultSet rs, long viewer) throws SQLException {
        String requester = rs.getString("requester_id"), runner = rs.getString("runner_id");
        String role = requester.equals(String.valueOf(viewer)) ? "requester"
                : String.valueOf(viewer).equals(runner) ? "runner" : "viewer";
        // The note (room number, phone tail, what exactly to buy) is for the two parties only.
        String note = "viewer".equals(role) ? "" : rs.getString("note");
        return new Errand(rs.getString("id"), rs.getString("campus_id"), requester, runner,
                rs.getString("title"), rs.getString("pickup"), rs.getString("dropoff"), note,
                rs.getInt("reward_cent"), rs.getString("state"), rs.getInt("epoch"), rs.getInt("reassigned"),
                time(rs, "deadline_at"), time(rs, "created_at"), time(rs, "updated_at"), role,
                rs.getString("request_id").startsWith("dining:"));
    }

    private static String text(String value, String label, int min, int max) {
        String v = value == null ? "" : value.strip();
        if (v.length() < min || v.length() > max)
            throw new ResponseStatusException(BAD_REQUEST, label + "应为 " + min + "～" + max + " 个字");
        return v;
    }

    private <T> T once(long user, String action, String key, String payload, Class<T> type, Supplier<T> command) {
        if (key == null || !key.matches("[!-~]{1,128}"))
            throw new ResponseStatusException(BAD_REQUEST, "请提供有效的 Idempotency-Key");
        String hash = TradeOrders.digest(payload);
        db.update("""
            INSERT INTO trade_request(user_id,action,request_key,digest,created_at)
            VALUES(?,?,?,?,UTC_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE digest=digest
            """, user, action, key, hash);
        var receipt = db.queryForMap("""
            SELECT digest,result FROM trade_request WHERE user_id=? AND action=? AND request_key=? FOR UPDATE
            """, user, action, key);
        if (!hash.equals(receipt.get("digest")))
            throw new ResponseStatusException(CONFLICT, "同一请求编号不能用于不同参数");
        if (receipt.get("result") != null) return json.readValue(receipt.get("result").toString(), type);
        T result = command.get();
        db.update("UPDATE trade_request SET result=? WHERE user_id=? AND action=? AND request_key=?",
                json.writeValueAsString(result), user, action, key);
        return result;
    }

    private long campusOf(long user) {
        return db.queryForObject("SELECT campus_id FROM app_user WHERE id=?", Long.class, user);
    }

    // ---- requester -------------------------------------------------------------------------------

    @Transactional
    public Errand post(long user, String key, Post form, String trace) {
        if (key!=null && key.startsWith("dining:")) throw new ResponseStatusException(BAD_REQUEST,"保留的请求编号");
        return create(user,key,form,trace);
    }

    public record Dispatch(String orderId, int attempt, long buyer, long campus, String pickup,
                           String destination, int rewardCent) {}

    @Transactional
    public String dispatch(Dispatch d,String trace) {
        if (d.orderId()==null || !d.orderId().matches("[a-f0-9]{64}") || d.attempt()<1 || campusOf(d.buyer())!=d.campus())
            throw new ResponseStatusException(BAD_REQUEST,"配送订单或校区无效");
        String key="dining:"+d.orderId()+":"+d.attempt();
        String note="送至："+text(d.destination(),"交接点",1,100)+"，配送酬金由商家在取货时支付";
        var post=new Post("校园配送 · 尾号 "+d.orderId().substring(58),d.pickup(),"校内交接点（接单后可见）",note,d.rewardCent());
        return create(d.buyer(),key,post,trace).id();
    }

    private Errand create(long user, String key, Post form, String trace) {
        if (form == null) throw new ResponseStatusException(BAD_REQUEST, "请填写跑腿内容");
        String title = text(form.title(), "标题", 2, 60), pickup = text(form.pickup(), "取件地点", key!=null && key.startsWith("dining:")?1:2, 80);
        String dropoff = text(form.dropoff(), "送达地点", 2, 80), note = text(form.note(), "备注", 0, 300);
        if (form.rewardCent() < 100 || form.rewardCent() > 20000)
            throw new ResponseStatusException(BAD_REQUEST, "酬金应为 1～200 元");
        return once(user, "errand-post", key, json.writeValueAsString(form), Errand.class, () -> {
            long id = ThreadLocalRandom.current().nextLong(1_000_000, 9_000_000_000_000_000L);
            db.update("""
                INSERT INTO errand_task(id,campus_id,requester_id,title,pickup,dropoff,note,reward_cent,state,epoch,
                                        deadline_at,request_id,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,'OPEN',0,UTC_TIMESTAMP(3)+INTERVAL ? SECOND,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """, id, campusOf(user), user, title, pickup, dropoff, note, form.rewardCent(), openSeconds, key);
            log(id, user, null, "", trace);
            return detail(user, id);
        });
    }

    // ---- runner qualification --------------------------------------------------------------------

    public Runner runner(long user) {
        return db.query("""
            SELECT r.*,s.username FROM errand_runner r JOIN student_account s ON s.user_id=r.user_id WHERE r.user_id=?
            """, Errands::runnerRow, user).stream().findFirst().orElse(null);
    }

    private static Runner runnerRow(ResultSet rs, int n) throws SQLException {
        return new Runner(rs.getString("user_id"), rs.getString("campus_id"), rs.getString("intro"),
                rs.getString("state"), rs.getString("review_reason"), time(rs, "updated_at"), rs.getString("username"));
    }

    @Transactional
    public Runner apply(long user, Apply form) {
        String intro = text(form == null ? null : form.intro(), "自我介绍", 4, 200);
        // Re-applying is allowed only after a rejection; a pending or approved application stays as is.
        db.update("""
            INSERT INTO errand_runner(user_id,campus_id,intro,state,created_at,updated_at)
            VALUES(?,?,?,'PENDING',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
            ON DUPLICATE KEY UPDATE
              intro=IF(state='REJECTED',VALUES(intro),intro),
              review_reason=IF(state='REJECTED','',review_reason),
              updated_at=IF(state='REJECTED',UTC_TIMESTAMP(3),updated_at),
              state=IF(state='REJECTED','PENDING',state)
            """, user, campusOf(user), intro);
        return runner(user);
    }

    public List<Runner> runners(String state) {
        if (!state.matches("PENDING|APPROVED|REJECTED|SUSPENDED"))
            throw new ResponseStatusException(BAD_REQUEST, "状态无效");
        return db.query("""
            SELECT r.*,s.username FROM errand_runner r JOIN student_account s ON s.user_id=r.user_id
            WHERE r.state=? ORDER BY r.updated_at,r.user_id LIMIT 200
            """, Errands::runnerRow, state);
    }

    @Transactional
    public Runner review(long operator, long user, Review form) {
        String reason = form == null || form.reason() == null ? "" : form.reason().strip();
        if (reason.length() > 200) throw new ResponseStatusException(BAD_REQUEST, "原因最多 200 字");
        if (form == null || form.approve() == null || (!form.approve() && reason.isEmpty()))
            throw new ResponseStatusException(BAD_REQUEST, "驳回或停用时请填写原因");
        String current = db.query("SELECT state FROM errand_runner WHERE user_id=? FOR UPDATE",
                (rs, n) -> rs.getString(1), user).stream().findFirst().orElseThrow(() ->
                new ResponseStatusException(NOT_FOUND, "没有这份申请"));
        // PENDING -> APPROVED/REJECTED; APPROVED -> SUSPENDED; SUSPENDED -> APPROVED.
        String next = switch (current) {
            case "PENDING" -> form.approve() ? "APPROVED" : "REJECTED";
            case "APPROVED" -> form.approve() ? null : "SUSPENDED";
            case "SUSPENDED" -> form.approve() ? "APPROVED" : null;
            default -> null;
        };
        if (next == null) throw new ResponseStatusException(CONFLICT, "申请状态已变化，请刷新后重试");
        db.update("""
            UPDATE errand_runner SET state=?,review_reason=?,reviewer_id=?,updated_at=UTC_TIMESTAMP(3)
            WHERE user_id=? AND state=?
            """, next, reason, operator, user, current);
        return runner(user);
    }

    // ---- reads -----------------------------------------------------------------------------------

    public List<Errand> hall(long user) {
        return db.query("""
            SELECT e.* FROM errand_task e JOIN app_user u ON u.id=? AND u.campus_id=e.campus_id
            WHERE e.state='OPEN' ORDER BY e.created_at DESC,e.id DESC LIMIT 50
            """, (rs, n) -> map(rs, user), user);
    }

    public List<Errand> mine(long user, String side) {
        String column = switch (side) {
            case "requester" -> "requester_id";
            case "runner" -> "runner_id";
            default -> throw new ResponseStatusException(BAD_REQUEST, "side 应为 requester 或 runner");
        };
        return db.query("SELECT * FROM errand_task WHERE " + column + "=? ORDER BY updated_at DESC,id DESC LIMIT 50",
                (rs, n) -> map(rs, user), user);
    }

    public Errand detail(long user, long id) {
        // OPEN errands are visible to the whole campus; afterwards only to the two parties.
        return db.query("""
            SELECT e.* FROM errand_task e JOIN app_user u ON u.id=?
            WHERE e.id=? AND (e.requester_id=u.id OR e.runner_id=u.id OR (e.state='OPEN' AND e.campus_id=u.campus_id))
            """, (rs, n) -> map(rs, user), user, id).stream().findFirst().orElseThrow(Errands::missing);
    }

    // ---- state machine ---------------------------------------------------------------------------

    /**
     * Pure decision for a user command. {@code epoch} is the epoch the caller presents (runner commands);
     * {@code due} means the current deadline has passed, after which only the timeout job may act.
     */
    static Step decide(Errand e, long actor, String action, int epoch, boolean due, boolean qualified) {
        boolean requester = String.valueOf(actor).equals(e.requesterId());
        boolean runner = String.valueOf(actor).equals(e.runnerId());
        switch (action) {
            case "grab" -> {
                if (requester) throw new ResponseStatusException(FORBIDDEN, "不能接自己发布的跑腿单");
                if (!qualified) throw new ResponseStatusException(FORBIDDEN, "请先申请成为跑腿员并通过审核");
                if (!"OPEN".equals(e.state()) || e.epoch() != epoch || due) throw conflict();
                return new Step("ACCEPTED", false, true, -1);
            }
            case "pickup", "deliver", "release" -> {
                if (!runner || e.epoch() != epoch) {
                    // A runner whose assignment was taken back keeps seeing 409, never someone else's errand.
                    if (requester) throw new ResponseStatusException(FORBIDDEN, "当前身份不能执行此操作");
                    throw conflict();
                }
                if ("pickup".equals(action) && "ACCEPTED".equals(e.state()) && !due)
                    return new Step("PICKED_UP", false, false, -2);
                if ("release".equals(action) && "ACCEPTED".equals(e.state()) && !due)
                    return new Step("OPEN", true, true, -3);
                if ("deliver".equals(action) && "PICKED_UP".equals(e.state()))
                    return new Step("DELIVERED", false, false, -4);
                throw conflict();
            }
            case "cancel" -> {
                if (e.dining()) throw new ResponseStatusException(CONFLICT,"已备好的配送单不能单独取消");
                if (!requester) throw new ResponseStatusException(FORBIDDEN, "只有发布者可以取消");
                if ("OPEN".equals(e.state()) || "ACCEPTED".equals(e.state()))
                    return new Step("CANCELLED", false, false, 0);
                throw conflict();
            }
            case "confirm" -> {
                if (!requester) throw new ResponseStatusException(FORBIDDEN, "只有发布者可以确认送达");
                if ("DELIVERED".equals(e.state())) return new Step("COMPLETED", false, false, 0);
                throw conflict();
            }
            default -> throw new ResponseStatusException(BAD_REQUEST, "未知操作");
        }
    }

    /** Pure decision for the timeout job: what an overdue errand turns into, or null if it is not due. */
    static Step expire(Errand e, boolean due) {
        if (!due) return null;
        return switch (e.state()) {
            case "OPEN" -> new Step("EXPIRED", false, false, 0);
            // The runner did not pick up in time: take it back and put it in the hall again.
            case "ACCEPTED" -> new Step("OPEN", true, true, -3);
            case "PICKED_UP" -> new Step("MANUAL_REVIEW", false, false, 0);
            case "DELIVERED" -> new Step("COMPLETED", false, false, 0);
            default -> null;
        };
    }

    private long seconds(long code) {
        return code == -1 ? pickupSeconds : code == -2 ? deliverSeconds : code == -3 ? openSeconds
                : code == -4 ? confirmSeconds : 0;
    }

    @Transactional
    public Errand act(long user, long id, String action, String key, Command body, String trace) {
        Command c = body == null ? new Command(0, "",null) : body;
        int epoch = c.epoch() == null ? 0 : c.epoch();
        String reason = c.reason() == null ? "" : c.reason().strip();
        if (reason.length() > 200) throw new ResponseStatusException(BAD_REQUEST, "原因最多 200 字");
        return once(user, "errand-" + action, key, id + ":" + epoch + ":" + reason, Errand.class, () -> {
            boolean qualified = false;
            if ("grab".equals(action)) {
                // Lock the runner row first: concurrent grabs by one runner queue here, so the active
                // count below cannot be raced past MAX_ACTIVE.
                qualified = db.query("SELECT state FROM errand_runner WHERE user_id=? FOR UPDATE",
                        (rs, n) -> rs.getString(1), user).stream().anyMatch("APPROVED"::equals);
                if (qualified) {
                    int active = db.queryForObject("""
                        SELECT COUNT(*) FROM errand_task WHERE runner_id=? AND state IN ('ACCEPTED','PICKED_UP')
                        """, Integer.class, user);
                    if (active >= MAX_ACTIVE)
                        throw new ResponseStatusException(CONFLICT, "同时最多进行 " + MAX_ACTIVE + " 单，请先完成手上的跑腿");
                }
            }
            Errand e = lock(user, id);
            Step step = decide(e, user, action, epoch, due(e), qualified);
            if (e.dining() && ("pickup".equals(action) || "deliver".equals(action)))
                codes.verify(e,action,c.code());
            apply(e, step, "grab".equals(action) ? user : null, user, reason, trace);
            return detail(user, id);
        });
    }

    private Errand lock(long user, long id) {
        var rows = db.query("""
            SELECT e.* FROM errand_task e JOIN app_user u ON u.id=?
            WHERE e.id=? AND (e.requester_id=u.id OR e.runner_id=u.id OR e.campus_id=u.campus_id) FOR UPDATE OF e
            """, (rs, n) -> map(rs, user), user, id);
        if (rows.isEmpty()) throw missing();
        Errand e = rows.getFirst();
        // Same campus but not a party and no longer open: behave as if it does not exist.
        if ("viewer".equals(e.role()) && !"OPEN".equals(e.state())) throw conflict();
        return e;
    }

    private boolean due(Errand e) {
        Instant now = db.queryForObject("SELECT UTC_TIMESTAMP(3)", LocalDateTime.class).toInstant(ZoneOffset.UTC);
        return !now.isBefore(e.deadlineAt());
    }

    /** Called by the scan job for one overdue errand. Returns true if it changed something. */
    @Transactional
    public boolean timeout(long id, String trace) {
        var rows = db.query("SELECT * FROM errand_task WHERE id=? FOR UPDATE", (rs, n) -> map(rs, 0), id);
        if (rows.isEmpty()) return false;
        Errand e = rows.getFirst();
        Step step = expire(e, due(e));
        if (step == null) return false;
        apply(e, step, null, null, "timeout", trace);
        return true;
    }

    private void apply(Errand e, Step step, Long newRunner, Long operator, String reason, String trace) {
        long id = Long.parseLong(e.id());
        long deadline = step.deadlineSeconds() < 0 ? seconds(step.deadlineSeconds()) : 0;
        int changed = db.update("""
            UPDATE errand_task SET state=?,
              runner_id=CASE WHEN ? THEN NULL WHEN ? IS NOT NULL THEN ? ELSE runner_id END,
              epoch=epoch+?, reassigned=reassigned+?,
              deadline_at=IF(?>0,UTC_TIMESTAMP(3)+INTERVAL ? SECOND,deadline_at),
              updated_at=UTC_TIMESTAMP(3)
            WHERE id=? AND state=? AND epoch=?
            """, step.state(), step.clearRunner(), newRunner, newRunner,
                step.bumpEpoch() ? 1 : 0, step.clearRunner() && operator == null ? 1 : 0,
                deadline, deadline, id, e.state(), e.epoch());
        if (changed != 1) throw conflict();
        log(id, operator, e.state(), reason, trace);
        notifyParties(e, step.state(), newRunner, operator);
    }

    private void log(long id, Long operator, String from, String reason, String trace) {
        db.update("""
            INSERT INTO errand_log(errand_id,operator_id,runner_id,epoch,from_state,to_state,reason,request_id,created_at)
            SELECT id,?,runner_id,epoch,?,state,?,?,UTC_TIMESTAMP(3) FROM errand_task WHERE id=?
            """, operator, from, reason, trace == null ? "" : trace.substring(0, Math.min(64, trace.length())), id);
    }

    private void notice(String title, String user, String errand, String state, String message) {
        if (user == null) return;
        db.update("""
            INSERT INTO errand_notice(user_id,errand_id,state,message,created_at) VALUES(?,?,?,?,UTC_TIMESTAMP(3))
            """, Long.parseLong(user), Long.parseLong(errand), state, message);
        // V0.14: the same notice in the unified notification center, in the same transaction.
        notices.add(Long.parseLong(user), "ERRAND", "跑腿「" + NoticeCenter.cut(title, 16) + "」", message,
                "errand:" + errand, null);
    }

    private void notifyParties(Errand before, String state, Long newRunner, Long operator) {
        String req = before.requesterId(), run = before.runnerId(), id = before.id();
        String t = before.title();
        switch (state) {
            case "ACCEPTED" -> notice(t, req, id, state, "跑腿员已接单，请留意取件进度");
            case "PICKED_UP" -> notice(t, req, id, state, "跑腿员已取件，正在送达途中");
            case "DELIVERED" -> notice(t, req, id, state, before.dining()?"餐品或商品已送达，请确认收货":"跑腿员已送达，请确认完成并当面结算酬金");
            case "COMPLETED" -> {
                notice(t, run, id, state, operator == null ? "超过确认期限，已自动完成" :
                        before.dining() ? "顾客已确认收货" : "发布者已确认完成，记得当面结算酬金");
                if (operator == null) notice(t, req, id, state, "超过确认期限，已自动完成");
            }
            case "CANCELLED" -> notice(t, run, id, state, "发布者已取消这单跑腿");
            case "EXPIRED" -> notice(t, req, id, state, "暂时无人接单，跑腿单已过期");
            case "MANUAL_REVIEW" -> {
                notice(t, req, id, state, "配送超时，平台将人工核实");
                notice(t, run, id, state, "配送超时，平台将人工核实");
            }
            case "OPEN" -> {
                if (operator == null) {
                    notice(t, req, id, state, "跑腿员超时未取件，已重新派到大厅");
                    notice(t, run, id, state, "超时未取件，这单已被收回");
                } else {
                    notice(t, req, id, state, "跑腿员放弃了这单，已重新派到大厅");
                }
            }
            default -> {}
        }
    }

    // ---- notices ---------------------------------------------------------------------------------

    public Notices notices(long user) {
        var items = db.query("""
            SELECT n.id,n.errand_id,n.state,n.message,e.title,n.read_at IS NOT NULL,n.created_at
            FROM errand_notice n JOIN errand_task e ON e.id=n.errand_id
            WHERE n.user_id=? ORDER BY n.id DESC LIMIT 30
            """, (rs, n) -> new Notice(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getBoolean(6), time(rs, "created_at")), user);
        int unread = db.queryForObject("SELECT COUNT(*) FROM errand_notice WHERE user_id=? AND read_at IS NULL",
                Integer.class, user);
        return new Notices(unread, items);
    }

    public void read(long user, long upTo) {
        db.update("UPDATE errand_notice SET read_at=UTC_TIMESTAMP(3) WHERE user_id=? AND id<=? AND read_at IS NULL",
                user, upTo);
    }
}
