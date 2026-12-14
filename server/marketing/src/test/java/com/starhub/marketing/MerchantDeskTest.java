package com.starhub.marketing;

import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class MerchantDeskTest {
    private static final LocalDate TODAY = LocalDate.parse("2026-12-14");

    @Test
    void rangeUsesShopCalendarDays() {
        var r = MerchantDesk.range("2026-12-01", "2026-12-02", "Asia/Shanghai", TODAY);
        // 00:00 in Shanghai is 16:00 UTC the day before; the end is exclusive.
        assertEquals(Instant.parse("2026-11-30T16:00:00Z"), r.start());
        assertEquals(Instant.parse("2026-12-02T16:00:00Z"), r.end());
        var d = MerchantDesk.range(null, null, "Asia/Shanghai", TODAY);
        assertEquals(LocalDate.parse("2026-12-08"), d.from());
        assertEquals(TODAY, d.to());
        var bad = MerchantDesk.range("2026-12-01", "2026-12-01", "Not/AZone", TODAY);
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), bad.start());
    }

    @Test
    void rangeRejectsReversedLongAndMalformed() {
        assertThrows(ResponseStatusException.class, () -> MerchantDesk.range("2026-12-03", "2026-12-01", "UTC", TODAY));
        assertThrows(ResponseStatusException.class, () -> MerchantDesk.range("2026-01-01", "2026-12-01", "UTC", TODAY));
        assertThrows(ResponseStatusException.class, () -> MerchantDesk.range("12/01/2026", null, "UTC", TODAY));
        assertDoesNotThrow(() -> MerchantDesk.range("2026-09-14", "2026-12-14", "UTC", TODAY));
    }

    @Test
    void invitesAreTenUnambiguousCharacters() {
        assertEquals("ABCDEFGH23", MerchantDesk.normalizeInvite(" abcd-efgh 23 "));
        assertNull(MerchantDesk.normalizeInvite("ABCDEFGH2O"));   // O is not in the alphabet
        assertNull(MerchantDesk.normalizeInvite("ABCDEFGH2"));
        assertNull(MerchantDesk.normalizeInvite(null));
    }
}
