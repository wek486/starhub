package com.starhub.marketing;

import com.starhub.common.ApiResponse;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/internal/marketing/payments")
class PaymentAdminController {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Optional<DiningPayments> channel;

    PaymentAdminController(JdbcTemplate db,PlatformTransactionManager manager,Optional<DiningPayments> channel) {
        this.db=db;
        this.tx=new TransactionTemplate(manager);
        this.channel=channel;
    }

    record Row(String id,String buyer,String shop,String orderState,String state,long total,long refund,
               String reason,String refundState,String created,String paidAt,String problem,int failures,String checkedAt) {}
    record Stats(long orders,long paidCount,long paid,long refunded,long refunds,long problems) {}
    record Page(Stats stats,long total,List<Row> rows,boolean online) {}
    record Check(Row local,DiningPayments.Entry ledger,String verdict) {}

    // Use one definition of confirmed refunds and anomalies for both counters and lists.
    private static final String SOURCE="""
        FROM (
          SELECT d.id,d.buyer,s.name AS shop,d.state AS order_state,p.state,d.total,d.created_at,p.paid_at,
            CASE WHEN p.state IN ('REFUNDING','PARTIALLY_REFUNDED','REFUNDED') THEN p.refund_cent
                 ELSE COALESCE(f.amount,0) END AS refund_amount,
            CASE WHEN d.state='CANCELLED' AND p.paid_at IS NOT NULL THEN '接单前取消或超时' ELSE f.reason END AS reason,
            CASE WHEN d.state='CANCELLED' AND p.paid_at IS NOT NULL THEN p.state ELSE f.state END AS refund_state,
            CASE WHEN w.mismatch=TRUE THEN '查单结果不一致'
                 WHEN p.state IN ('PAYING','REFUNDING') AND w.failures>0 THEN '渠道处理失败，等待重试'
                 WHEN p.state IN ('PAYING','REFUNDING') AND p.retry_at<TIMESTAMPADD(MINUTE,-1,UTC_TIMESTAMP(3)) THEN '处理任务逾期'
                 WHEN p.state='UNPAID' AND d.created_at<TIMESTAMPADD(MINUTE,-16,UTC_TIMESTAMP(3)) THEN '超时未关闭'
                 WHEN p.state='PAID' AND d.state='CANCELLED' THEN '取消后未退款'
                 WHEN p.state IN ('REFUNDING','PARTIALLY_REFUNDED','REFUNDED') AND
                    (p.refund_cent<=0 OR p.refund_cent>d.total OR p.paid_at IS NULL) THEN '退款金额异常'
            END AS problem,w.failures,w.checked_at
          FROM dining_payment p JOIN dining_order d ON d.id=p.order_id JOIN shop s ON s.id=d.shop_id
          LEFT JOIN dining_refund f ON f.order_id=d.id LEFT JOIN dining_payment_watch w ON w.order_id=d.id
        ) x WHERE 1=1
        """;

    private static String time(java.sql.ResultSet r,String column) throws java.sql.SQLException {
        var v=r.getObject(column,LocalDateTime.class);
        return v==null?null:v.toInstant(ZoneOffset.UTC).toString();
    }

    private List<Row> rows(String where,Object... args) {
        return db.query("SELECT * "+SOURCE+where,(r,n)->new Row(r.getString("id"),r.getString("buyer"),
            r.getString("shop"),r.getString("order_state"),r.getString("state"),r.getLong("total"),
            r.getLong("refund_amount"),r.getString("reason"),r.getString("refund_state"),time(r,"created_at"),
            time(r,"paid_at"),r.getString("problem"),r.getInt("failures"),time(r,"checked_at")),args);
    }

    @GetMapping
    ApiResponse<Page> list(@RequestParam String tab,@RequestParam int days,@RequestParam int page,
                           @RequestParam(defaultValue="") String keyword,@RequestParam(defaultValue="") String state,
                           @RequestAttribute String requestId) {
        if (!Set.of(0,1,7,30,90).contains(days) || page<1 || page>1000000 || keyword.length()>80 ||
            !Set.of("","UNPAID","PAYING","PAID","CLOSED","REFUNDING","PARTIALLY_REFUNDED","REFUNDED").contains(state))
            throw new ResponseStatusException(BAD_REQUEST,"筛选条件无效");
        String extra=switch(tab) {
            case "all" -> "";
            case "refund" -> " AND refund_state IS NOT NULL";
            case "issue" -> " AND problem IS NOT NULL";
            default -> throw new ResponseStatusException(BAD_REQUEST,"未知列表");
        };
        var args=new ArrayList<Object>();
        var filter=new StringBuilder();
        if (days>0) {
            filter.append(" AND created_at>=?");
            args.add(LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(days-1).atStartOfDay().minusHours(8));
        }
        if (!keyword.isBlank()) {
            filter.append(" AND (LOCATE(?,id)>0 OR LOCATE(?,shop)>0 OR CAST(buyer AS CHAR(24))=?)");
            for (int i=0;i<3;i++) args.add(keyword.strip());
        }
        if (!state.isEmpty()) {
            filter.append(" AND state=?");
            args.add(state);
        }
        return tx.execute(t->{
            Stats stats=db.queryForObject("""
                SELECT COUNT(*),COUNT(paid_at),SUM(CASE WHEN paid_at IS NOT NULL THEN total ELSE 0 END),
                  SUM(CASE WHEN state IN ('PARTIALLY_REFUNDED','REFUNDED') THEN refund_amount ELSE 0 END),
                  COUNT(refund_state),COUNT(problem)
                """+SOURCE+filter,(r,n)->new Stats(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),
                    r.getLong(5),r.getLong(6)),args.toArray());
            long count=tab.equals("refund")?stats.refunds:tab.equals("issue")?stats.problems:stats.orders;
            args.add((page-1)*20);
            var data=rows(filter+extra+" ORDER BY created_at DESC,id DESC LIMIT 20 OFFSET ?",args.toArray());
            return ApiResponse.ok(new Page(stats,count,data,channel.isPresent()),requestId);
        });
    }

    @PostMapping("/{id}/query")
    ApiResponse<Check> query(@PathVariable String id,@RequestAttribute(MarketingGuard.OPERATOR) Long operator,
                             @RequestAttribute String requestId) {
        if (!id.matches("[a-f0-9]{64}")) throw new ResponseStatusException(BAD_REQUEST,"订单号无效");
        if (rows(" AND id=?",id).isEmpty()) throw new ResponseStatusException(NOT_FOUND,"支付单不存在");
        var client=channel.orElseThrow(()->new ResponseStatusException(SERVICE_UNAVAILABLE,"模拟支付未开启"));
        DiningPayments.Entry entry;
        try { entry=client.lookup(id); }
        catch (RuntimeException e) { throw new ResponseStatusException(SERVICE_UNAVAILABLE,"支付服务暂不可用，请稍后重试"); }
        return tx.execute(t->{
            db.queryForObject("SELECT state FROM dining_payment WHERE order_id=? FOR UPDATE",String.class,id);
            Row local=rows(" AND id=?",id).getFirst();
            boolean processing=Set.of("PAYING","REFUNDING").contains(local.state);
            long expected=Set.of("REFUNDED","PARTIALLY_REFUNDED").contains(local.state)?local.refund:0;
            boolean match=entry.found()==(local.paidAt!=null) && (!entry.found() ||
                (local.buyer.equals(entry.buyer()) && local.total==entry.total() && expected==entry.refunded()));
            boolean mismatch=!processing && !match;
            db.update("""
                INSERT INTO dining_payment_watch(order_id,mismatch,checked_at,checked_by)
                VALUES(?,?,UTC_TIMESTAMP(3),?) ON DUPLICATE KEY UPDATE mismatch=?,checked_at=UTC_TIMESTAMP(3),checked_by=?
                """,id,mismatch,operator,mismatch,operator);
            return ApiResponse.ok(new Check(rows(" AND id=?",id).getFirst(),entry,
                processing?"PROCESSING":match?"MATCH":"MISMATCH"),requestId);
        });
    }
}
