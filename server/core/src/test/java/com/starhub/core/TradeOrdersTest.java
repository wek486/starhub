package com.starhub.core;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static com.starhub.core.TradeOrders.*;

class TradeOrdersTest {
    private final Instant now = Instant.parse("2026-12-12T15:30:00.123Z");

    private Order sample(String state) {
        return new Order("9876543210987654","101","1","3","测试商品","说明",
                List.of(Listing.Image.of("a".repeat(32))),1999,state,now.plusSeconds(900),now,now);
    }

    @Test void replayAfterNewReservationDoesNotReleaseListing() {
        assertNull(decide(sample("CANCELLED"),null,"timeout",true,false));
        assertNull(decide(sample("EXPIRED"),null,"timeout",true,false));
        // Simulate an old RESERVED job with a stale view of a listing now held by another order.
        assertNull(decide(sample("RESERVED"),null,"timeout",true,false));
        assertNull(decide(sample("RESERVED"),null,"timeout",false,true));
        assertEquals(new Change("EXPIRED","ON_SALE"),decide(sample("RESERVED"),null,"timeout",true,true));
    }

    @Test void bothPartiesMayCancelBeforeHandoverOnly() {
        for (long actor : List.of(1L,3L)) {
            assertEquals(new Change("CANCELLED","ON_SALE"),decide(sample("RESERVED"),actor,"cancel",false,true));
            for (String terminal : List.of("HANDED_OVER","COMPLETED","CANCELLED","EXPIRED","MANUAL_REVIEW")) {
                var ex=assertThrows(ResponseStatusException.class,()->decide(sample(terminal),actor,"cancel",false,true));
                assertEquals(409,ex.getStatusCode().value());
            }
        }
    }

    @Test void handoverAndReceiptEnforceDifferentActors() {
        var reserved = sample("RESERVED");
        var handed = sample("HANDED_OVER");
        assertEquals(new Change("HANDED_OVER",null),decide(reserved,3L,"handover",false,true));
        assertEquals(new Change("COMPLETED","SOLD"),decide(handed,1L,"confirm",false,true));
        assertEquals(403,assertThrows(ResponseStatusException.class,
                ()->decide(reserved,1L,"handover",false,true)).getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,
                ()->decide(handed,3L,"confirm",false,true)).getStatusCode().value());
        assertEquals(404,assertThrows(ResponseStatusException.class,
                ()->decide(reserved,2L,"cancel",false,true)).getStatusCode().value());
    }

    @Test void lateHandoverFailsAndUnconfirmedDeliveryDoesNotRelist() {
        assertEquals(409,assertThrows(ResponseStatusException.class,
                ()->decide(sample("RESERVED"),3L,"handover",true,true)).getStatusCode().value());
        assertEquals(new Change("MANUAL_REVIEW",null),
                decide(sample("HANDED_OVER"),null,"timeout",true,true));
        assertNull(decide(sample("MANUAL_REVIEW"),null,"timeout",true,true));
        assertNull(decide(sample("COMPLETED"),null,"timeout",true,true));
    }

    @Test void receiptRoundTripRetainsOriginalOrderAndSnapshot() {
        var mapper = JsonMapper.builder().build();
        Order order = sample("RESERVED");
        assertEquals(order,mapper.readValue(mapper.writeValueAsString(order),Order.class));
        var snapshot = new Snapshot(order.title(),order.description(),order.images());
        assertEquals(snapshot,mapper.readValue(mapper.writeValueAsString(snapshot),Snapshot.class));
        assertNotEquals(digest("101:1"),digest("101:2"));
    }
}
