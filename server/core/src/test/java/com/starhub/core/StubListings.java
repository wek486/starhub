package com.starhub.core;

import java.time.LocalDateTime;
import java.util.List;

/** Base test double: every query fails unless a test overrides it. */
class StubListings implements ListingMapper {
    public Long campusOf(long userId) { throw new AssertionError("campusOf"); }
    public List<Listing> findPage(long campusId, long offset, int size) { throw new AssertionError("findPage"); }
    public long count(long campusId) { throw new AssertionError("count"); }
    public Listing findOne(long campusId, long id) { throw new AssertionError("findOne"); }
    public List<Listing> visible(long campusId, List<Long> ids, Long categoryId, Long min, Long max) {
        throw new AssertionError("visible");
    }
    public List<Listing> browse(long campusId, String q, Long categoryId, Long min, Long max,
                                LocalDateTime afterTime, Long afterId, int limit) {
        throw new AssertionError("browse");
    }
    public List<Listing> suggest(long campusId, String q, int limit) { throw new AssertionError("suggest"); }

    static Listing item(long id, long campus, String title, String description, long price, LocalDateTime published) {
        return new Listing(Long.toString(id), title, description, price, "1", "数码", published, "ON_SALE", 1, null,
            Long.toString(campus), "3", null);
    }
}
