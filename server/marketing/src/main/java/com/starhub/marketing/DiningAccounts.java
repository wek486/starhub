package com.starhub.marketing;

import java.time.*;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/** Offline settlements. Only the recipient can confirm a receipt. All amounts are in fen. */
@Service
@ConditionalOnProperty(name="starhub.dining.enabled",havingValue="true")
class DiningAccounts {
    private final JdbcTemplate db;
    private final Dining dining;
    private final TransactionTemplate tx;

    DiningAccounts(JdbcTemplate db,Dining dining,PlatformTransactionManager manager) {
        this.db=db;
        this.dining=dining;
        this.tx=new TransactionTemplate(manager);
    }

    record Event(String state,String note,Instant at) {}
    record Refund(String id,String shop,int total,boolean buyer,boolean manager,int amount,String reason,
                  String state,boolean mockWechat,List<Event> history) {}
    record Request(String action,Integer amount,String note) {}
    record CaseRow(String id,String shop,int amount,String reason,String state,Instant updated) {}
    record Job(String id,String shop,String errand,int amount,Instant earned,Instant paid,Instant received) {}
    record Income(long count,long total,long outstanding,long received,long today,long month,List<Job> jobs,long matches) {}
    record Day(String date,int orders,long total,long refund) {}
    record Popular(String name,long sold,long gross) {}
    record Report(int orders,int completed,int cancelled,int pendingRefunds,long total,long discount,long refunds,
                  long rewards,List<Day> days,List<Popular> popular) {}

    private static void require(boolean ok,String reason) {
        if (!ok) throw new ResponseStatusException(CONFLICT,reason);
    }

    private static Instant instant(java.sql.ResultSet r,String column) throws java.sql.SQLException {
        var value=r.getObject(column,LocalDateTime.class);
        return value==null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private Refund lookup(Dining.Actor a,String id,boolean lock) {
        var data=db.query("""
            SELECT d.id,s.name,d.total,d.buyer,m.role,f.amount,f.reason,f.state,EXISTS(SELECT 1 FROM dining_payment p WHERE p.order_id=d.id)
            FROM dining_order d JOIN shop s ON s.id=d.shop_id
            LEFT JOIN shop_member m ON m.shop_id=d.shop_id AND m.user_id=? AND m.state='ACTIVE' AND s.state='ACTIVE'
            LEFT JOIN dining_refund f ON f.order_id=d.id
            WHERE d.id=? AND d.campus_id=? AND d.state='DONE' AND (d.buyer=? OR m.user_id IS NOT NULL)
            """+(lock?" FOR UPDATE":""),(r,n)->new Refund(r.getString(1),r.getString(2),r.getInt(3),
                r.getLong(4)==a.user(),"MANAGER".equals(r.getString(5)),r.getInt(6),r.getString(7),
                r.getString(8),r.getBoolean(9),new ArrayList<>()),a.user(),id,a.campus(),a.user());
        return data.stream().findFirst().orElseThrow(()->new ResponseStatusException(NOT_FOUND,"找不到可售后的订单"));
    }

    Refund refund(Dining.Actor a,String id) {
        return tx.execute(t->{
            Refund result=lookup(a,id,false);
            result.history.addAll(db.query("""
                SELECT state,note,created_at FROM dining_refund_event WHERE order_id=? ORDER BY id
                """,(r,n)->new Event(r.getString(1),r.getString(2),instant(r,"created_at")),id));
            return result;
        });
    }

    private static int offset(int page) {
        if (page<1 || page>1000000) throw new ResponseStatusException(BAD_REQUEST,"页码无效");
        return (page-1)*20;
    }

    List<CaseRow> cases(Dining.Actor a,Long shop,String filter,int page) {
        String condition=switch(filter) {
            case "ALL" -> "";
            case "OPEN" -> " AND f.state IN ('REQUESTED','PROCESSING','APPROVED','PAID','DISPUTED','CHECK_PAYMENT')";
            case "MINE" -> shop==null ? " AND f.state IN ('PAID','REJECTED','CHECK_PAYMENT')"
                                      : " AND f.state IN ('REQUESTED','APPROVED','DISPUTED','CHECK_PAYMENT')";
            default -> throw new ResponseStatusException(BAD_REQUEST,"筛选条件无效");
        };
        return tx.execute(t->{
            if (shop!=null) dining.staff(a,shop,true);
            return db.query("""
                SELECT d.id,s.name,f.amount,f.reason,f.state,f.updated_at
                FROM dining_refund f JOIN dining_order d ON d.id=f.order_id JOIN shop s ON s.id=d.shop_id
                WHERE d.campus_id=? AND
                """+(shop==null?" d.buyer=?":" d.shop_id=?")+condition+
                " ORDER BY f.updated_at DESC,d.id DESC LIMIT 20 OFFSET ?",
                (r,n)->new CaseRow(r.getString(1),r.getString(2),r.getInt(3),r.getString(4),r.getString(5),
                    instant(r,"updated_at")),a.campus(),shop==null?a.user():shop,offset(page));
        });
    }

    void change(Dining.Actor a,String id,Request request) {
        String note=request.note==null?"":request.note.strip();
        if (request.action==null || note.length()>200) throw new ResponseStatusException(BAD_REQUEST,"请检查操作和说明");
        tx.executeWithoutResult(t->{
            Refund f=lookup(a,id,true);
            boolean buyer=f.buyer;
            if (!buyer && !f.manager) throw new ResponseStatusException(FORBIDDEN,"仅店长可处理退款");
            String next;
            if ("apply".equals(request.action) && buyer && f.state==null) {
                require(request.amount!=null && request.amount>0 && request.amount<=f.total && !note.isBlank(),"请填写退款原因，金额不能超过券后应付");
                next="REQUESTED";
                db.update("""
                    INSERT INTO dining_refund(order_id,amount,reason,state,created_at,updated_at)
                    VALUES(?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                    """,id,request.amount,note,next);
            } else {
                if (f.state==null) throw new ResponseStatusException(CONFLICT,"暂无售后申请");
                next=switch (request.action) {
                    case "approve" -> !buyer && Set.of("REQUESTED","DISPUTED").contains(f.state) ? "APPROVED" : null;
                    case "reject" -> !buyer && Set.of("REQUESTED","DISPUTED").contains(f.state) && !note.isBlank() ? "REJECTED" : null;
                    case "pay" -> !buyer && "APPROVED".equals(f.state) ? "PAID" : null;
                    case "receive" -> buyer && Set.of("PAID","CHECK_PAYMENT").contains(f.state) ? "REFUNDED" : null;
                    case "dispute" -> buyer && Set.of("PAID","REJECTED").contains(f.state) && !note.isBlank()
                        ? ("PAID".equals(f.state)?"CHECK_PAYMENT":"DISPUTED") : null;
                    case "recheck" -> !buyer && "CHECK_PAYMENT".equals(f.state) && !note.isBlank() ? "PAID" : null;
                    case "withdraw" -> buyer && Set.of("REQUESTED","DISPUTED").contains(f.state) ? "WITHDRAWN" : null;
                    default -> null;
                };
                require(next!=null,"请检查身份、处理状态及必填说明");
                if (f.mockWechat && "APPROVED".equals(next)) {
                    require(db.update("""
                        UPDATE dining_payment SET state='REFUNDING',refund_cent=?,retry_at=UTC_TIMESTAMP(3)
                        WHERE order_id=? AND state='PAID'
                        """,f.amount,id)==1,"支付状态不允许退款");
                    next="PROCESSING";
                }
                require(db.update("""
                    UPDATE dining_refund SET state=?,response=?,operator_id=?,updated_at=UTC_TIMESTAMP(3)
                    WHERE order_id=? AND state=?
                    """,next,note,a.user(),id,f.state)==1,"售后状态已变化");
            }
            db.update("""
                INSERT INTO dining_refund_event(order_id,actor,state,note,created_at)
                VALUES(?,?,?,?,UTC_TIMESTAMP(3))
                """,id,a.user(),next,note);
        });
    }

    void settle(Dining.Actor a,String id,boolean received) {
        tx.executeWithoutResult(t->{
            if (received) {
                require(db.update("""
                    UPDATE dining_earning SET received_at=UTC_TIMESTAMP(3)
                    WHERE order_id=? AND runner_id=? AND received_at IS NULL
                    AND EXISTS (SELECT 1 FROM dining_order WHERE id=? AND campus_id=?)
                    """,id,a.user(),id,a.campus())==1,"酬金已确认或不属于当前账号");
            } else {
                Long shop=db.query("SELECT shop_id FROM dining_order WHERE id=? AND campus_id=? AND state='DONE'",
                    (r,n)->r.getLong(1),id,a.campus()).stream().findFirst()
                    .orElseThrow(()->new ResponseStatusException(NOT_FOUND,"订单不存在"));
                dining.staff(a,shop,false);
                require(db.update("""
                    UPDATE dining_earning SET paid_at=UTC_TIMESTAMP(3),paid_by=?
                    WHERE order_id=? AND paid_at IS NULL AND received_at IS NULL AND runner_id<>?
                    """,a.user(),id,a.user())==1,"该笔酬金已登记或不可操作");
            }
        });
    }

    Income income(Dining.Actor a) {
        return income(a,"ALL",1);
    }

    Income income(Dining.Actor a,String filter,int page) {
        String condition=switch(filter) {
            case "ALL" -> "";
            case "OPEN" -> " AND e.received_at IS NULL";
            case "RECEIVED" -> " AND e.received_at IS NOT NULL";
            default -> throw new ResponseStatusException(BAD_REQUEST,"筛选条件无效");
        };
        var date=LocalDate.now(ZoneId.of("Asia/Shanghai"));
        return tx.execute(t->{
            var jobs=db.query("""
                SELECT e.order_id,s.name,x.errand_id,e.reward_cent,e.earned_at,e.paid_at,e.received_at
                FROM dining_earning e JOIN dining_order d ON d.id=e.order_id JOIN shop s ON s.id=d.shop_id
                JOIN dining_delivery x ON x.order_id=d.id WHERE e.runner_id=? AND d.campus_id=?
                """+condition+" ORDER BY CASE WHEN e.received_at IS NULL THEN 0 ELSE 1 END,e.earned_at DESC,e.order_id LIMIT 20 OFFSET ?",
                (r,n)->new Job(r.getString(1),r.getString(2),r.getString(3),r.getInt(4),
                    instant(r,"earned_at"),instant(r,"paid_at"),instant(r,"received_at")),a.user(),a.campus(),offset(page));
            long matches=db.queryForObject("""
                SELECT COUNT(*) FROM dining_earning e JOIN dining_order d ON e.order_id=d.id
                WHERE e.runner_id=? AND d.campus_id=?
                """+condition,Long.class,a.user(),a.campus());
            return db.queryForObject("""
                SELECT COUNT(*),SUM(reward_cent),SUM(CASE WHEN received_at IS NULL THEN reward_cent ELSE 0 END),
                  SUM(CASE WHEN received_at IS NOT NULL THEN reward_cent ELSE 0 END),
                  SUM(CASE WHEN received_at>=? THEN reward_cent ELSE 0 END),
                  SUM(CASE WHEN received_at>=? THEN reward_cent ELSE 0 END)
                FROM dining_earning e JOIN dining_order d ON e.order_id=d.id WHERE e.runner_id=? AND d.campus_id=?
                """,(r,n)->new Income(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),r.getLong(6),jobs,matches),
                start(date),start(date.withDayOfMonth(1)),a.user(),a.campus());
        });
    }

    private static LocalDateTime start(LocalDate date) {
        return date.atStartOfDay().minusHours(8);
    }

    Report report(Dining.Actor a,long shop,int days) {
        if (days!=1 && days!=7 && days!=30) throw new ResponseStatusException(BAD_REQUEST,"请选择今天、近七天或近三十天");
        var today=LocalDate.now(ZoneId.of("Asia/Shanghai"));
        var since=start(today.minusDays(days-1));
        return tx.execute(t->{
            dining.staff(a,shop,true);
            var trend=db.query("""
                SELECT CAST(TIMESTAMPADD(HOUR,8,d.created_at) AS DATE) AS day_key,COUNT(*),SUM(d.total),
                       SUM(CASE WHEN f.state='REFUNDED' THEN f.amount ELSE 0 END)
                FROM dining_order d LEFT JOIN dining_refund f ON f.order_id=d.id
                WHERE d.shop_id=? AND d.created_at>=? AND d.state='DONE'
                GROUP BY day_key ORDER BY day_key
                """,(r,n)->new Day(r.getString(1),r.getInt(2),r.getLong(3),r.getLong(4)),shop,since);
            var top=db.query("""
                SELECT l.title,SUM(l.qty),SUM(COALESCE(v.gross,l.cents*l.qty)) AS gross
                FROM dining_order d JOIN dining_line l ON l.order_id=d.id
                LEFT JOIN (SELECT order_id,item_id,SUM(cents*qty) AS gross FROM dining_selection GROUP BY order_id,item_id) v
                  ON v.order_id=l.order_id AND v.item_id=l.item_id
                WHERE d.shop_id=? AND d.created_at>=? AND d.state='DONE'
                GROUP BY l.item_id,l.title ORDER BY SUM(l.qty) DESC,gross DESC,l.item_id LIMIT 10
                """,(r,n)->new Popular(r.getString(1),r.getLong(2),r.getLong(3)),shop,since);
            return db.queryForObject("""
                SELECT COUNT(*),SUM(CASE WHEN d.state='DONE' THEN 1 ELSE 0 END),
                  SUM(CASE WHEN d.state='CANCELLED' THEN 1 ELSE 0 END),
                  SUM(CASE WHEN f.state IN ('REQUESTED','PROCESSING','APPROVED','PAID','DISPUTED','CHECK_PAYMENT') THEN 1 ELSE 0 END),
                  SUM(CASE WHEN d.state='DONE' THEN d.total ELSE 0 END),
                  SUM(CASE WHEN d.state='DONE' THEN d.discount ELSE 0 END),
                  SUM(CASE WHEN f.state='REFUNDED' THEN f.amount ELSE 0 END),SUM(e.reward_cent)
                FROM dining_order d LEFT JOIN dining_refund f ON f.order_id=d.id
                LEFT JOIN dining_earning e ON e.order_id=d.id WHERE d.shop_id=? AND d.created_at>=?
                """,(r,n)->new Report(r.getInt(1),r.getInt(2),r.getInt(3),r.getInt(4),r.getLong(5),
                    r.getLong(6),r.getLong(7),r.getLong(8),trend,top),shop,since);
        });
    }
}
