package com.starhub.core;

import static org.junit.jupiter.api.Assertions.*;

import com.starhub.common.RequestIds;
import org.junit.jupiter.api.Test;

class RequestIdsTest {
    @Test
    void keepsAGatewayUuid() {
        String id = "3f2b8c1e-9a4d-4e7b-8c21-5d6e7f809a1b";
        assertTrue(RequestIds.valid(id));
        assertEquals(id, RequestIds.accept(id));
    }

    @Test
    void replacesAnythingElse() {
        for (String bad : new String[] {null, "", "abc", "3F2B8C1E-9A4D-4E7B-8C21-5D6E7F809A1B",
                "3f2b8c1e-9a4d-4e7b-8c21-5d6e7f809a1b\nINFO forged line", "3f2b8c1e-9a4d-4e7b-8c21-5d6e7f809a1b0"}) {
            assertFalse(RequestIds.valid(bad), String.valueOf(bad));
            String issued = RequestIds.accept(bad);
            assertTrue(RequestIds.valid(issued));
            assertNotEquals(bad, issued);
        }
    }
}
