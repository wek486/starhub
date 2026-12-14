package com.starhub.core;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * V0.12 campus community: posts, lost and found, comments, reports and moderation.
 *
 * <p>Rules: everything is scoped to the author's campus. A person reports a post at most once (primary
 * key); the post row is locked while counting, so N concurrent reports add exactly N and the automatic
 * hide happens once. A lost or found post that was resolved can be archived and leaves the feed.
 * Writes are idempotent through a unique (author, Idempotency-Key).
 */
@Service
public class Community {
    private final JdbcTemplate db;
    private final int hideAfter;

    private final NoticeCenter notices;

    public Community(JdbcTemplate db, NoticeCenter notices,
                     @Value("${starhub.community.hide-after-reports:3}") int hideAfter) {
        this.notices = notices;
        this.db = db;
        this.hideAfter = hideAfter;
    }

    public record NewPost(String kind, String title, String body, String place) {}
    public record NewComment(String body) {}
    public record Report(String reason) {}
    public record Moderate(String action, String reason) {}
    public record Post(String id, String campusId, String authorId, String authorName, String kind, String title,
                       String body, String place, String state, String hiddenReason, int commentCount,
                       int reportCount, Instant createdAt, Instant updatedAt, boolean mine) {}
    public record Comment(String id, String authorId, String authorName, String body, Instant createdAt) {}
    public record Detail(Post post, List<Comment> comments, boolean reported) {}
    public record Page(List<Post> items, String nextCursor) {}

    static final Set<String> KINDS = Set.of("POST", "LOST", "FOUND");

    private static Instant time(ResultSet rs, String c) throws SQLException {
        return rs.getObject(c, LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }

    private static Post map(ResultSet rs, long viewer) throws SQLException {
        return new Post(rs.getString("id"), rs.getString("campus_id"), rs.getString("author_id"),
                rs.getString("username"), rs.getString("kind"), rs.getString("title"), rs.getString("body"),
                rs.getString("place"), rs.getString("state"), rs.getString("hidden_reason"),
                rs.getInt("comment_count"), rs.getInt("report_count"), time(rs, "created_at"),
                time(rs, "updated_at"), rs.getLong("author_id") == viewer);
    }

    static String text(String value, String label, int min, int max) {
        String v = value == null ? "" : value.strip();
        if (v.length() < min || v.length() > max)
            throw new ResponseStatusException(BAD_REQUEST, label + "应为 " + min + "～" + max + " 个字");
        return v;
    }

    static void key(String key) {
        if (key == null || !key.matches("[!-~]{1,128}"))
            throw new ResponseStatusException(BAD_REQUEST, "请提供有效的 Idempotency-Key");
    }

    private static final String SELECT = """
        SELECT p.*,s.username FROM community_post p JOIN student_account s ON s.user_id=p.author_id
        """;

    @Transactional
    public Post create(long user, String requestKey, NewPost form) {
        key(requestKey);
        if (form == null || form.kind() == null || !KINDS.contains(form.kind()))
            throw new ResponseStatusException(BAD_REQUEST, "类型应为 POST、LOST 或 FOUND");
        String title = text(form.title(), "标题", 2, 60), body = text(form.body(), "正文", 2, 1000);
        String place = text(form.place(), "地点", "POST".equals(form.kind()) ? 0 : 2, 60);
        long id = ThreadLocalRandom.current().nextLong(1_000_000, 9_000_000_000_000_000L);
        // The unique (author, request_id) turns a retried request into a no-op that returns the first post.
        db.update("""
            INSERT IGNORE INTO community_post(id,campus_id,author_id,kind,title,body,place,state,request_id,created_at,updated_at)
            SELECT ?,campus_id,id,?,?,?,?,'VISIBLE',?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3) FROM app_user WHERE id=?
            """, id, form.kind(), title, body, place, requestKey, user);
        Post post = db.query(SELECT + " WHERE p.author_id=? AND p.request_id=?", (rs, n) -> map(rs, user), user, requestKey)
                .getFirst();
        if (!post.title().equals(title) || !post.body().equals(body))
            throw new ResponseStatusException(CONFLICT, "同一请求编号不能用于不同内容");
        return post;
    }

    public Page feed(long user, String kind, String cursor) {
        if (kind != null && !kind.isEmpty() && !KINDS.contains(kind))
            throw new ResponseStatusException(BAD_REQUEST, "类型无效");
        LocalDateTime beforeTime = LocalDateTime.of(9999, 1, 1, 0, 0);
        long beforeId = Long.MAX_VALUE;
        if (cursor != null && !cursor.isEmpty()) {
            var parts = cursor.split(":");
            try {
                beforeTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(Long.parseLong(parts[0])), ZoneOffset.UTC);
                beforeId = Long.parseLong(parts[1]);
            } catch (RuntimeException ex) {
                throw new ResponseStatusException(BAD_REQUEST, "游标无效");
            }
        }
        boolean any = kind == null || kind.isEmpty();
        var items = db.query(SELECT + """
            JOIN app_user u ON u.id=? AND u.campus_id=p.campus_id
            WHERE p.state IN ('VISIBLE','RESOLVED') AND (? OR p.kind=?)
              AND (p.created_at<? OR (p.created_at=? AND p.id<?))
            ORDER BY p.created_at DESC,p.id DESC LIMIT 21
            """, (rs, n) -> map(rs, user), user, any, any ? "" : kind, beforeTime, beforeTime, beforeId);
        String next = null;
        if (items.size() > 20) {
            items = items.subList(0, 20);
            Post last = items.getLast();
            next = last.createdAt().toEpochMilli() + ":" + last.id();
        }
        return new Page(items, next);
    }

    public List<Post> mine(long user) {
        return db.query(SELECT + " WHERE p.author_id=? ORDER BY p.created_at DESC,p.id DESC LIMIT 50",
                (rs, n) -> map(rs, user), user);
    }

    private Post visible(long user, long id, boolean lock) {
        // Visible to the campus while VISIBLE or RESOLVED; the author also sees archived and hidden ones.
        return db.query(SELECT + """
            JOIN app_user u ON u.id=? AND u.campus_id=p.campus_id
            WHERE p.id=? AND (p.state IN ('VISIBLE','RESOLVED') OR p.author_id=u.id)
            """ + (lock ? " FOR UPDATE OF p" : ""), (rs, n) -> map(rs, user), user, id)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "帖子不存在或不可见"));
    }

    public Detail detail(long user, long id) {
        Post post = visible(user, id, false);
        var comments = db.query("""
            SELECT c.id,c.author_id,s.username,c.body,c.created_at FROM community_comment c
            JOIN student_account s ON s.user_id=c.author_id WHERE c.post_id=? ORDER BY c.id LIMIT 200
            """, (rs, n) -> new Comment(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                time(rs, "created_at")), id);
        boolean reported = db.queryForObject("SELECT COUNT(*)>0 FROM community_report WHERE post_id=? AND reporter_id=?",
                Boolean.class, id, user);
        return new Detail(post, comments, reported);
    }

    @Transactional
    public Detail comment(long user, long id, String requestKey, NewComment form) {
        key(requestKey);
        String body = text(form == null ? null : form.body(), "评论", 1, 300);
        Post post = visible(user, id, true);
        if (!List.of("VISIBLE", "RESOLVED").contains(post.state()))
            throw new ResponseStatusException(CONFLICT, "帖子已归档或被隐藏，不能评论");
        int inserted = db.update("""
            INSERT IGNORE INTO community_comment(post_id,author_id,body,request_id,created_at)
            VALUES(?,?,?,?,UTC_TIMESTAMP(3))
            """, id, user, body, requestKey);
        if (inserted == 1) {
            db.update("UPDATE community_post SET comment_count=comment_count+1 WHERE id=?", id);
            if (!post.mine()) {
                long comment = db.queryForObject("SELECT id FROM community_comment WHERE author_id=? AND request_id=?",
                        Long.class, user, requestKey);
                notices.add(Long.parseLong(post.authorId()), "COMMUNITY", "「" + NoticeCenter.cut(post.title(), 16) + "」有新评论",
                        body, "post:" + id, "comment:" + comment);
            }
        }
        return detail(user, id);
    }

    @Transactional
    public Post resolve(long user, long id) {
        Post post = visible(user, id, true);
        if (!post.mine()) throw new ResponseStatusException(FORBIDDEN, "只有发布者可以标记已解决");
        if ("POST".equals(post.kind())) throw new ResponseStatusException(BAD_REQUEST, "只有失物招领可以标记已解决");
        if ("RESOLVED".equals(post.state())) return post;
        change(id, "VISIBLE", "RESOLVED");
        return visible(user, id, false);
    }

    @Transactional
    public Post archive(long user, long id) {
        Post post = visible(user, id, true);
        if (!post.mine()) throw new ResponseStatusException(FORBIDDEN, "只有发布者可以归档");
        if ("ARCHIVED".equals(post.state())) return post;
        // Lost and found must be resolved first, so an open case never disappears by mistake.
        String from = "POST".equals(post.kind()) ? "VISIBLE" : "RESOLVED";
        if (!from.equals(post.state()))
            throw new ResponseStatusException(CONFLICT, "POST".equals(post.kind()) ? "帖子状态已变化" : "请先标记为已解决再归档");
        change(id, from, "ARCHIVED");
        return visible(user, id, false);
    }

    private void change(long id, String from, String to) {
        if (db.update("UPDATE community_post SET state=?,updated_at=UTC_TIMESTAMP(3) WHERE id=? AND state=?", to, id, from) != 1)
            throw new ResponseStatusException(CONFLICT, "帖子状态已变化，请刷新");
    }

    @Transactional
    public Detail report(long user, long id, Report form) {
        String reason = text(form == null ? null : form.reason(), "举报原因", 2, 100);
        Post post = visible(user, id, true);   // the row lock serialises concurrent reports on this post
        if (post.mine()) throw new ResponseStatusException(BAD_REQUEST, "不能举报自己的帖子");
        int inserted = db.update("""
            INSERT IGNORE INTO community_report(post_id,reporter_id,reason,created_at) VALUES(?,?,?,UTC_TIMESTAMP(3))
            """, id, user, reason);
        if (inserted == 1) {
            db.update("UPDATE community_post SET report_count=report_count+1 WHERE id=?", id);
            if (post.reportCount() + 1 >= hideAfter && List.of("VISIBLE", "RESOLVED").contains(post.state())) {
                db.update("""
                    UPDATE community_post SET hidden_from=state,state='HIDDEN',hidden_reason='多人举报，等待平台核实',
                      updated_at=UTC_TIMESTAMP(3) WHERE id=?
                    """, id);
                db.update("""
                    INSERT INTO community_moderation(post_id,operator_id,action,reason,created_at)
                    VALUES(?,NULL,'AUTO_HIDE',?,UTC_TIMESTAMP(3))
                    """, id, hideAfter + " 人举报后自动隐藏");
                notices.add(Long.parseLong(post.authorId()), "COMMUNITY", "帖子已被暂时隐藏",
                        "「" + NoticeCenter.cut(post.title(), 20) + "」被多人举报，平台核实后会恢复或处理", "post:" + id, null);
            }
        }
        // A reporter who can no longer see the post gets an empty detail instead of an error.
        var rows = db.query(SELECT + " WHERE p.id=? AND (p.state IN ('VISIBLE','RESOLVED') OR p.author_id=?)",
                (rs, n) -> map(rs, user), id, user);
        return rows.isEmpty() ? new Detail(null, List.of(), true) : detail(user, id);
    }

    // ---- platform moderation (RuoYi through /internal/admin) --------------------------------------

    public List<Post> queue(String filter) {
        String where = switch (filter) {
            case "hidden" -> "p.state='HIDDEN'";
            case "reported" -> "p.state IN ('VISIBLE','RESOLVED') AND p.report_count>0";
            default -> throw new ResponseStatusException(BAD_REQUEST, "filter 应为 hidden 或 reported");
        };
        return db.query(SELECT + " WHERE " + where + " ORDER BY p.report_count DESC,p.updated_at DESC LIMIT 200",
                (rs, n) -> map(rs, 0), new Object[0]);
    }

    @Transactional
    public Post moderate(long operator, long id, Moderate form) {
        String reason = form == null || form.reason() == null ? "" : form.reason().strip();
        if (reason.length() < 2 || reason.length() > 200)
            throw new ResponseStatusException(BAD_REQUEST, "请填写 2～200 字的处置原因");
        String state = db.query("SELECT state FROM community_post WHERE id=? FOR UPDATE", (rs, n) -> rs.getString(1), id)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "帖子不存在"));
        String action = form.action() == null ? "" : form.action();
        switch (action) {
            case "HIDE" -> {
                if (!List.of("VISIBLE", "RESOLVED").contains(state)) throw new ResponseStatusException(CONFLICT, "帖子状态已变化");
                db.update("""
                    UPDATE community_post SET hidden_from=state,state='HIDDEN',hidden_reason=?,updated_at=UTC_TIMESTAMP(3)
                    WHERE id=?
                    """, reason, id);
            }
            case "RESTORE" -> {
                if (!"HIDDEN".equals(state)) throw new ResponseStatusException(CONFLICT, "帖子状态已变化");
                // Earlier reports stay on record but no longer count, so the post is not hidden again at once.
                db.update("""
                    UPDATE community_post SET state=IFNULL(hidden_from,'VISIBLE'),hidden_from=NULL,hidden_reason='',
                      report_count=0,updated_at=UTC_TIMESTAMP(3) WHERE id=?
                    """, id);
            }
            default -> throw new ResponseStatusException(BAD_REQUEST, "action 应为 HIDE 或 RESTORE");
        }
        db.update("INSERT INTO community_moderation(post_id,operator_id,action,reason,created_at) VALUES(?,?,?,?,UTC_TIMESTAMP(3))",
                id, operator, action, reason);
        Post result = db.query(SELECT + " WHERE p.id=?", (rs, n) -> map(rs, 0), id).getFirst();
        String title = "「" + NoticeCenter.cut(result.title(), 20) + "」";
        if ("HIDE".equals(action))
            notices.add(Long.parseLong(result.authorId()), "COMMUNITY", "帖子已被平台隐藏", title + "：" + reason, "post:" + id, null);
        else
            notices.add(Long.parseLong(result.authorId()), "COMMUNITY", "帖子已恢复显示", title + "经平台核实后已恢复", "post:" + id, null);
        return result;
    }
}
