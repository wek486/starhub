package com.starhub.marketing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.BAD_REQUEST;

/** Operation log of administrator actions on recovery and anomalies (table ops_action). */
@Component
public class OpsLog {
    private final JdbcTemplate db;

    OpsLog(JdbcTemplate db) {
        this.db = db;
    }

    public record Entry(String id, String campaignId, String requestId, String action, String operatorId, String reason,
                        String beforeState, String afterState, String result, String traceId, Instant createdAt) {}

    /** Every manual action needs a reason the next administrator can read. */
    static String reason(String reason) {
        String value = reason == null ? "" : reason.strip();
        if (value.length() < 2 || value.length() > 200) throw new ResponseStatusException(BAD_REQUEST, "请填写 2～200 字的操作原因");
        return value;
    }

    private static String cut(String value, int max) {
        if (value == null) return "";
        return value.length() > max ? value.substring(0, max) : value;
    }

    void record(Long campaign, String request, String action, long operator, String reason, String before, String after,
                String result, String trace) {
        db.update("""
            INSERT INTO ops_action(campaign_id,request_id,action,operator_id,reason,before_state,after_state,result,
                trace_id,created_at) VALUES(?,?,?,?,?,?,?,?,?,UTC_TIMESTAMP(3))
            """, campaign, request, cut(action, 32), operator, cut(reason == null ? "-" : reason, 200), cut(before, 40),
                cut(after, 40), cut(result, 200), cut(trace, 64));
    }

    List<Entry> list(Long campaign, String request, int limit) {
        StringBuilder sql = new StringBuilder("""
            SELECT id,campaign_id,request_id,action,operator_id,reason,before_state,after_state,result,trace_id,created_at
            FROM ops_action WHERE 1=1
            """);
        List<Object> args = new ArrayList<>();
        if (campaign != null) {
            sql.append(" AND campaign_id=?");
            args.add(campaign);
        }
        if (request != null && !request.isBlank()) {
            sql.append(" AND request_id=?");
            args.add(request.strip());
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(Math.max(1, Math.min(limit, 200)));
        return db.query(sql.toString(), (rs, n) -> new Entry(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9),
                rs.getString(10), Campaigns.utc(rs, "created_at")), args.toArray());
    }
}
