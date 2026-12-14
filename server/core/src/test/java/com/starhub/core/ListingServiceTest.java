package com.starhub.core;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ListingServiceTest {
    private final Listing item = new Listing("99", "教材", "高数", 2000, "3", "教材", null,
            "ON_SALE",1,null,"101",null,null);
    private final ListingService service = new ListingService(new StubListings() {
        @Override
        public Long campusOf(long userId) {
            return userId == 1 ? 101L : 202L;
        }

        @Override
        public List<Listing> findPage(long campusId, long offset, int size) {
            return campusId == 101 && offset == 0 && size == 20 ? List.of(item) : List.of();
        }

        @Override
        public long count(long campusId) {
            return campusId == 101 ? 1 : 0;
        }

        @Override
        public Listing findOne(long campusId, long id) {
            return campusId == 101 && id == 99 ? item : null;
        }
    }, ListingCache.disabled());

    @Test
    void resolvesCampusFromUserBeforeQuerying() {
        assertEquals(List.of(item), service.page(1, 1, 20).items());
        assertEquals(0, service.page(2, 1, 20).total());
        assertEquals(item, service.detail(1, 99));
        var error = assertThrows(ResponseStatusException.class, () -> service.detail(2, 99));
        assertEquals(404, error.getStatusCode().value());
    }

    @Test
    void preservesTotalOnEmptyPage() {
        var page = service.page(1, 2, 20);
        assertTrue(page.items().isEmpty());
        assertEquals(1, page.total());
    }

    @Test
    void rejectsInvalidPageBounds() {
        assertThrows(ResponseStatusException.class, () -> service.page(1, 0, 20));
        assertThrows(ResponseStatusException.class, () -> service.page(1, 1, 0));
        assertThrows(ResponseStatusException.class, () -> service.page(1, 1, 51));
    }
}
