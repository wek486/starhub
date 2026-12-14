package com.starhub.core;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class OutboxRelayTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void legacyListingKeepsSnapshotVersionAndExactId() {
        var claim = new OutboxRelay.Claim("event", "ListingChanged", "9123456789012345678",
                null, null, Instant.EPOCH, null, """
                {"version":7,"campusId":"2","status":"RESERVED"}
                """, 0, "lease");
        var event = json.readTree(json.writeValueAsBytes(claim.event(json)));
        assertEquals("9123456789012345678", event.get("aggregateId").asString());
        assertEquals("event", event.get("traceId").asString());
        assertEquals("2", event.get("campusId").asString());
        assertEquals(7, event.get("version").asInt());
        assertEquals("RESERVED", event.get("payload").get("status").asString());
        assertEquals("1970-01-01T00:00:00Z", event.get("occurredAt").asString());
    }

    @Test
    void legacyOrderUsesOrderCampusAndVersion() {
        var claim = new OutboxRelay.Claim("event", "OrderChanged", "1",
                null, "3", Instant.EPOCH, "trace", """
                {"state":"MANUAL_REVIEW"}
                """, 0, "lease");
        var event = claim.event(json);
        assertEquals("3", event.campusId());
        assertEquals(3, event.version());
        assertEquals("trace", event.traceId());
        assertEquals(1, OutboxWriter.orderVersion("RESERVED"));
        assertEquals(2, OutboxWriter.orderVersion("EXPIRED"));
        assertThrows(IllegalArgumentException.class, () -> OutboxWriter.orderVersion("UNKNOWN"));
    }

    @Test
    void retryDelayIsBounded() {
        assertEquals(1, OutboxRelay.delay(0));
        assertEquals(4, OutboxRelay.delay(2));
        assertEquals(256, OutboxRelay.delay(99));
    }

    @Test
    void priceBounds() {
        assertThrows(IllegalArgumentException.class, () -> new PublishingService.Price(0, 1));
        assertThrows(IllegalArgumentException.class, () -> new PublishingService.Price(100000000, 1));
        assertEquals(1, new PublishingService.Price(1, 1).priceCent());
    }
}
