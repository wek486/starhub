package com.starhub.core;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static com.starhub.core.Errands.*;

/** The errand state machine without a database: who may do what, in which state, with which epoch. */
class ErrandsTest {
    private final Instant now = Instant.parse("2026-12-14T08:00:00Z");
    private static final long REQUESTER = 1, RUNNER = 3, OTHER = 2;

    private Errand errand(String state, Long runner, int epoch) {
        return new Errand("7001", "1", "1", runner == null ? null : runner.toString(), "取快递", "菜鸟驿站",
                "6 号楼", "", 500, state, epoch, 0, now, now, now, "viewer",false);
    }

    private static int status(Runnable r) {
        return assertThrows(ResponseStatusException.class, r::run).getStatusCode().value();
    }

    @Test void grabNeedsQualificationOpenStateAndCurrentEpoch() {
        var open = errand("OPEN", null, 4);
        assertEquals(new Step("ACCEPTED", false, true, -1), decide(open, RUNNER, "grab", 4, false, true));
        assertEquals(403, status(() -> decide(open, RUNNER, "grab", 4, false, false)));
        assertEquals(403, status(() -> decide(open, REQUESTER, "grab", 4, false, true)));
        // Stale hall data (old epoch), a passed deadline and a taken errand are all conflicts.
        assertEquals(409, status(() -> decide(open, RUNNER, "grab", 3, false, true)));
        assertEquals(409, status(() -> decide(open, RUNNER, "grab", 4, true, true)));
        assertEquals(409, status(() -> decide(errand("ACCEPTED", OTHER, 5), RUNNER, "grab", 5, false, true)));
    }

    @Test void onlyTheCurrentRunnerWithTheCurrentEpochMovesTheErrand() {
        var accepted = errand("ACCEPTED", RUNNER, 5);
        assertEquals("PICKED_UP", decide(accepted, RUNNER, "pickup", 5, false, false).state());
        // Same person, assignment from an earlier epoch: fenced off.
        assertEquals(409, status(() -> decide(accepted, RUNNER, "pickup", 4, false, false)));
        assertEquals(409, status(() -> decide(accepted, OTHER, "pickup", 5, false, false)));
        assertEquals(403, status(() -> decide(accepted, REQUESTER, "pickup", 5, false, false)));
        // Too late to pick up: only the timeout job may act now.
        assertEquals(409, status(() -> decide(accepted, RUNNER, "pickup", 5, true, false)));
        var picked = errand("PICKED_UP", RUNNER, 5);
        assertEquals("DELIVERED", decide(picked, RUNNER, "deliver", 5, false, false).state());
        assertEquals(409, status(() -> decide(picked, RUNNER, "release", 5, false, false)));
    }

    @Test void releaseReturnsToHallWithNewEpoch() {
        var step = decide(errand("ACCEPTED", RUNNER, 2), RUNNER, "release", 2, false, false);
        assertEquals(new Step("OPEN", true, true, -3), step);
    }

    @Test void requesterCancelsBeforePickupAndConfirmsAfterDelivery() {
        for (String s : List.of("OPEN", "ACCEPTED"))
            assertEquals("CANCELLED", decide(errand(s, RUNNER, 1), REQUESTER, "cancel", 0, false, false).state());
        for (String s : List.of("PICKED_UP", "DELIVERED", "COMPLETED", "EXPIRED", "CANCELLED"))
            assertEquals(409, status(() -> decide(errand(s, RUNNER, 1), REQUESTER, "cancel", 0, false, false)));
        assertEquals(403, status(() -> decide(errand("OPEN", null, 0), RUNNER, "cancel", 0, false, false)));
        assertEquals("COMPLETED", decide(errand("DELIVERED", RUNNER, 1), REQUESTER, "confirm", 0, false, false).state());
        assertEquals(403, status(() -> decide(errand("DELIVERED", RUNNER, 1), RUNNER, "confirm", 1, false, false)));
        assertEquals(409, status(() -> decide(errand("PICKED_UP", RUNNER, 1), REQUESTER, "confirm", 0, false, false)));
    }

    @Test void timeoutPathsAndNoOpWhenNotDue() {
        assertNull(expire(errand("ACCEPTED", RUNNER, 1), false));
        assertEquals("EXPIRED", expire(errand("OPEN", null, 0), true).state());
        var reassign = expire(errand("ACCEPTED", RUNNER, 1), true);
        assertTrue(reassign.clearRunner() && reassign.bumpEpoch());
        assertEquals("OPEN", reassign.state());
        assertEquals("MANUAL_REVIEW", expire(errand("PICKED_UP", RUNNER, 1), true).state());
        assertEquals("COMPLETED", expire(errand("DELIVERED", RUNNER, 1), true).state());
        for (String terminal : List.of("COMPLETED", "CANCELLED", "EXPIRED", "MANUAL_REVIEW"))
            assertNull(expire(errand(terminal, RUNNER, 1), true));
    }
}
