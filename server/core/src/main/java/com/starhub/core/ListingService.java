package com.starhub.core;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional(readOnly = true)
public class ListingService {
    public record Page(List<Listing> items, long total, int page, int size) {}

    private final ListingMapper mapper;
    private final ListingCache cache;

    public ListingService(ListingMapper mapper, ListingCache cache) {
        this.mapper = mapper;
        this.cache = cache;
    }

    public Page page(long userId, int page, int size) {
        if (page < 1 || size < 1 || size > 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "页码至少为 1，每页数量应为 1～50");
        }
        long campus = campusOf(userId);
        return new Page(mapper.findPage(campus, (page - 1L) * size, size),
                mapper.count(campus), page, size);
    }

    // No surrounding transaction: a cache hit or a coalesced wait must not hold a pooled connection.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Listing detail(long userId, long id) {
        // The viewer's campus is always read live; the cache key includes it.
        long campus = campusOf(userId);
        Listing listing = cache.get(campus, id, () -> mapper.findOne(campus, id));
        if (listing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "商品不存在或不可见");
        }
        return listing;
    }

    private long campusOf(long userId) {
        Long campus = mapper.campusOf(userId);
        if (campus == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "用户尚未关联校区");
        }
        return campus;
    }
}
