package com.starhub.core;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
public class OrderExpiryJob {
    private static final Logger log = LoggerFactory.getLogger(OrderExpiryJob.class);
    private final TradeOrders service;
    private final JdbcTemplate db;

    public OrderExpiryJob(TradeOrders service, JdbcTemplate db) {
        this.service = service;
        this.db = db;
    }

    @Scheduled(fixedDelayString="${STARHUB_ORDER_SCAN_MS:30000}")
    public void scan() {
        long last = 0;
        while (true) {
            var page = db.queryForList("""
                SELECT id FROM trade_order WHERE state IN ('RESERVED','HANDED_OVER')
                  AND expires_at<=UTC_TIMESTAMP(3) AND id>? ORDER BY id LIMIT 100
                """,Long.class,last);
            for (Long id : page) {
                try {
                    service.timeout(id);
                } catch (RuntimeException ex) {
                    log.error("Unable to expire order {}",id,ex);
                }
            }
            if (page.size()<100) return;
            last = page.getLast();
        }
    }
}
