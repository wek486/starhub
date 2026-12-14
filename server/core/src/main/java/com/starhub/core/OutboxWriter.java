package com.starhub.core;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

@Component
@Transactional(propagation = Propagation.MANDATORY)
public class OutboxWriter {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ListingCache cache;

    public OutboxWriter(JdbcTemplate db, ObjectMapper json, ListingCache cache) {
        this.db = db;
        this.json = json;
        this.cache = cache;
    }

    public Listing listing(Listing listing, String trace) {
        append("ListingChanged", listing.id(), listing.version(), listing, trace);
        // Same event also reaches the starhub.listing-cache queue, which retries a failed eviction.
        long campus = Long.parseLong(listing.campusId()), id = Long.parseLong(listing.id());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { cache.evictQuietly(campus, id); }
        });
        return listing;
    }

    public void order(TradeOrders.Order order, String trace) {
        append("OrderChanged", order.id(), orderVersion(order.state()), order, trace);
    }

    // The V0.4 state machine has no cycles, including the two timeout paths.
    static int orderVersion(String state) {
        return switch (state) {
            case "RESERVED" -> 1;
            case "CANCELLED", "EXPIRED", "HANDED_OVER" -> 2;
            case "MANUAL_REVIEW", "COMPLETED" -> 3;
            default -> throw new IllegalArgumentException("Unknown order state");
        };
    }

    private void append(String type, String id, int version, Object payload, String trace) {
        db.update("""
            INSERT INTO outbox(event_id,event_type,aggregate_id,version,payload,trace_id,created_at)
            VALUES(?,?,?,?,?,?,UTC_TIMESTAMP(3))
            """, UUID.randomUUID().toString(), type, Long.parseLong(id), version,
            json.writeValueAsString(payload), trace);
    }
}
