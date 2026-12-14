package com.starhub.marketing;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class CampaignRulesTest {
    private static final Instant NOW = Instant.parse("2026-12-13T08:00:00Z");

    private static Campaigns.Form form(String start, String end, String expires, Integer total) {
        return new Campaigns.Form(1L, "免费拿铁兑换券", "限本校", start, end, expires, total, 1);
    }

    @Test
    void validatesWindowStockAndExpiry() {
        var ok = Campaigns.validate(form("2026-12-13T09:00:00Z", "2026-12-13T10:00:00Z", "2026-12-31T00:00:00Z", 100), NOW);
        assertEquals(Instant.parse("2026-12-13T09:00:00Z"), ok.start());
        for (var bad : List.of(
                form("2026-12-13T10:00:00Z", "2026-12-13T09:00:00Z", "2026-12-31T00:00:00Z", 100),
                form("2026-12-13T09:00:00Z", "2026-12-13T10:00:00Z", "2026-12-13T09:30:00Z", 100),
                form("2026-12-13T09:00:00Z", "2026-12-13T10:00:00Z", "2026-12-31T00:00:00Z", 0),
                form("2026-12-13T09:00:00Z", "2026-12-13T10:00:00Z", "2026-12-31T00:00:00Z", -5),
                form("2026-12-13T09:00:00Z", "2026-12-13T10:00:00Z", "2026-12-31T00:00:00Z", null),
                form("2026-12-12T09:00:00Z", "2026-12-12T10:00:00Z", "2026-12-31T00:00:00Z", 100),
                form("2026-12-13 09:00", "2026-12-13T10:00:00Z", "2026-12-31T00:00:00Z", 100),
                form("2026-11-01T09:00:00Z", "2026-12-13T10:00:00Z", "2026-12-31T00:00:00Z", 100))) {
            assertThrows(ResponseStatusException.class, () -> Campaigns.validate(bad, NOW), bad.toString());
        }
        assertThrows(ResponseStatusException.class, () -> Campaigns.validate(
                new Campaigns.Form(1L, " ", "", "2026-12-13T09:00:00Z", "2026-12-13T10:00:00Z", "2026-12-31T00:00:00Z", 1, 1), NOW));
    }

    @Test
    void phaseSeparatesUpcomingSoldOutPausedAndEnded() {
        var c = new Campaigns.Campaign(1, 1, "店", 1, "Asia/Shanghai", "t", "", NOW.plusSeconds(60), NOW.plusSeconds(120),
                NOW.plusSeconds(999), 10, 10, "READY", null, 1, NOW);
        assertEquals("UPCOMING", ClaimService.phase(c, NOW, 10, false));
        assertEquals("LIVE", ClaimService.phase(c, NOW.plusSeconds(60), 10, false));
        assertEquals("SOLD_OUT", ClaimService.phase(c, NOW.plusSeconds(61), 0, false));
        assertEquals("PAUSED", ClaimService.phase(c, NOW.plusSeconds(61), 3, true));
        assertEquals("ENDED", ClaimService.phase(c, NOW.plusSeconds(120), 3, false));
    }

    @Test
    void parsesScriptRepliesAndRequestIds() {
        var a = Reservations.admission(List.of("ACCEPTED", "7.abc", "1700000000000"));
        assertEquals(Reservations.Outcome.ACCEPTED, a.outcome());
        assertEquals("7.abc", a.requestId());
        assertEquals(Reservations.Outcome.SOLD_OUT, Reservations.admission(List.of("SOLD_OUT", "")).outcome());
        assertEquals("STOCK_MISSING", Reservations.admission(List.of("UNAVAILABLE", "STOCK_MISSING")).detail());
        assertEquals(Reservations.Outcome.UNAVAILABLE, Reservations.admission(List.of()).outcome());
        String id = Reservations.newRequestId(4242);
        assertEquals(4242, Reservations.campaignOf(id));
        assertThrows(IllegalArgumentException.class, () -> Reservations.campaignOf("4242.zz"));
        assertThrows(IllegalArgumentException.class, () -> Reservations.campaignOf("../etc"));
        var p = Reservations.Pending.parse("PROCESSING|12|1700000000000");
        assertEquals(12, p.userId());
        assertNull(Reservations.Pending.parse("garbage"));
    }
}
