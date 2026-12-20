package com.starhub.marketing;

import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Durable dispatch and reconciliation. No network calls while holding database locks.
 * A versioned lease fences a late response after another instance has taken over. */
@Component
@ConditionalOnProperty(name="starhub.dining.enabled",havingValue="true")
class DeliveryRelay {
    private static final Logger log=LoggerFactory.getLogger(DeliveryRelay.class);
    private final JdbcTemplate db;
    private final Dining dining;
    private final CoreClient core;
    private final String key;
    private final TransactionTemplate tx;

    DeliveryRelay(JdbcTemplate db,Dining dining,CoreClient core,
                  @Value("${STARHUB_INTERNAL_KEY}") String key,PlatformTransactionManager manager) {
        this.db=db;
        this.dining=dining;
        this.core=core;
        this.key=key;
        tx=new TransactionTemplate(manager);
    }

    record Job(CoreClient.Dispatch dispatch,Long errand,long version) {}

    @Scheduled(fixedDelay=2000)
    void sync() {
        var jobs=db.query("""
            SELECT d.id,x.attempt,d.buyer,d.campus_id,d.pickup,d.destination,x.reward_cent,x.errand_id,x.version
            FROM dining_delivery x JOIN dining_order d ON x.order_id=d.id
            WHERE x.next_sync<=UTC_TIMESTAMP(3) AND x.state NOT IN ('COMPLETED','EXPIRED','MANUAL_REVIEW','CANCELLED')
            ORDER BY x.next_sync,x.order_id LIMIT 100
            """,(r,n)->new Job(new CoreClient.Dispatch(r.getString(1),r.getInt(2),r.getLong(3),r.getLong(4),
                    r.getString(5),r.getString(6),r.getInt(7)),r.getObject(8,Long.class),r.getLong(9)));
        var tracking=new HashMap<String,Job>();
        for (var job:jobs) {
            String id=job.dispatch.orderId();
            if (db.update("""
                UPDATE dining_delivery SET version=version+1,next_sync=TIMESTAMPADD(SECOND,15,UTC_TIMESTAMP(3))
                WHERE order_id=? AND version=? AND next_sync<=UTC_TIMESTAMP(3)
                """,id,job.version)!=1) continue;
            if (job.errand!=null) {
                tracking.put(job.errand.toString(),job);
                continue;
            }
            try {
                long errand=Long.parseLong(core.dispatch(key,job.dispatch).data());
                db.update("""
                    UPDATE dining_delivery SET errand_id=?,state='OPEN',next_sync=UTC_TIMESTAMP(3)
                    WHERE order_id=? AND version=? AND errand_id IS NULL
                    """,errand,id,job.version+1);
            } catch (RuntimeException ex) {
                log.warn("Delivery dispatch retry scheduled for {} ({})",id,ex.getClass().getSimpleName());
            }
        }
        if (tracking.isEmpty()) return;
        try {
            var ids=tracking.values().stream().map(Job::errand).toList();
            for (var status:core.status(key,ids).data()) {
                Job job=tracking.get(status.id());
                if (job!=null) apply(job,status);
            }
        } catch (RuntimeException ex) {
            log.warn("Delivery reconciliation retry scheduled ({})",ex.getClass().getSimpleName());
        }
    }

    private void apply(Job job,CoreClient.Status status) {
        String state=status.state();
        String orderState=switch(state) {
            case "COMPLETED" -> "DONE";
            case "EXPIRED" -> "UNCLAIMED";
            case "CANCELLED","MANUAL_REVIEW" -> "MANUAL_REVIEW";
            case "OPEN","ACCEPTED","PICKED_UP","DELIVERED" -> "DISPATCHING";
            default -> throw new IllegalArgumentException("Unknown errand state");
        };
        String id=job.dispatch.orderId();
        tx.executeWithoutResult(t->{
            if (db.update("""
                UPDATE dining_delivery SET state=?,next_sync=TIMESTAMPADD(SECOND,6,UTC_TIMESTAMP(3))
                WHERE order_id=? AND version=? AND errand_id=?
                """,state,id,job.version+1,job.errand)!=1) return;
            if ("DISPATCHING".equals(orderState)) return;
            if (db.update("UPDATE dining_order SET state=? WHERE id=? AND state='DISPATCHING'",orderState,id)==1
                    && "DONE".equals(orderState)) {
                db.update("INSERT INTO dining_runner_review(order_id,runner_id) VALUES(?,?)",id,status.runnerId());
                db.update("""
                    INSERT INTO dining_earning(order_id,runner_id,reward_cent,earned_at)
                    VALUES(?,?,?,UTC_TIMESTAMP(3))
                    """,id,status.runnerId(),job.dispatch.rewardCent());
                dining.countSales(id);
            }
        });
    }
}
