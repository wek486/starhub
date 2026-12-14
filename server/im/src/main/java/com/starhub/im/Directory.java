package com.starhub.im;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * Listing and account facts from Core, the owner of both. Never trusted from the client. Users are
 * cached for user-cache-ms (campus membership does not change in this product), listings for
 * listing-cache-ms. When Core cannot be reached a listing answer up to ten minutes old is reused so a
 * short Core outage does not stop an ongoing chat; conversation creation always asks Core.
 */
@Component
public class Directory {
    private static final Logger log = LoggerFactory.getLogger(Directory.class);
    static final long STALE_MS = 600_000;
    /** States in which the buyer and seller may keep writing (the trade is alive or just finished). */
    static final Set<String> CHAT_OPEN = Set.of("ON_SALE", "RESERVED", "SOLD");

    public record Listing(long id, long campusId, long sellerId, String sellerName, String status, String title,
                          long priceCent, String image) {
        boolean shareable(long campus) {
            return campusId == campus && "ON_SALE".equals(status);
        }

        boolean chatOpen(long campus) {
            return campusId == campus && CHAT_OPEN.contains(status);
        }
    }

    public record User(long id, String name, long campusId) {}

    private record Hit<T>(T value, long at) {}

    /** Marker for "Core says this listing does not exist". */
    private static final Listing ABSENT = new Listing(0, 0, 0, "", "ABSENT", "", 0, null);

    private final LongFunction<Listing> listings;
    private final LongFunction<User> users;
    private final long listingTtl, userTtl;
    private final Map<Long, Hit<Listing>> listingCache = new ConcurrentHashMap<>();
    private final Map<Long, Hit<User>> userCache = new ConcurrentHashMap<>();

    @Autowired
    Directory(CoreClient core, @Value("${STARHUB_INTERNAL_KEY}") String key,
              @Value("${starhub.im.listing-cache-ms}") long listingTtl, @Value("${starhub.im.user-cache-ms}") long userTtl) {
        this(id -> {
            try {
                var r = core.listing(key, id);
                var l = r == null ? null : r.data();
                if (l == null) return null;
                return new Listing(Long.parseLong(l.id()), l.campusId(), l.sellerId() == null ? 0 : Long.parseLong(l.sellerId()),
                        l.sellerName() == null ? "" : l.sellerName(), l.status(), l.title(), l.priceCent(), l.image());
            } catch (feign.FeignException.NotFound missing) {
                return null;
            }
        }, id -> {
            try {
                var r = core.user(key, id);
                var u = r == null ? null : r.data();
                return u == null ? null : new User(Long.parseLong(u.id()), u.name(), u.campusId());
            } catch (feign.FeignException.NotFound missing) {
                return null;
            }
        }, listingTtl, userTtl);
        if (key.length() < 32) throw new IllegalStateException("STARHUB_INTERNAL_KEY too short");
    }

    Directory(LongFunction<Listing> listings, LongFunction<User> users, long listingTtl, long userTtl) {
        this.listings = listings;
        this.users = users;
        this.listingTtl = listingTtl;
        this.userTtl = userTtl;
    }

    /** The caller's account; 401 when Core no longer knows it, 503 when Core is unavailable. */
    User user(long id) {
        long now = System.currentTimeMillis();
        Hit<User> hit = userCache.get(id);
        if (hit != null && now - hit.at() < userTtl) return hit.value();
        User u;
        try {
            u = users.apply(id);
        } catch (RuntimeException unavailable) {
            log.warn("Core user lookup failed for user {}: {}", id, unavailable.getClass().getSimpleName());
            if (hit != null) return hit.value();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "账号服务暂时不可用");
        }
        if (u == null) throw new ResponseStatusException(UNAUTHORIZED, "请重新登录");
        if (userCache.size() > 50_000) userCache.clear();
        userCache.put(id, new Hit<>(u, now));
        return u;
    }

    /** Fresh answer from Core (no cache); null when the listing does not exist. */
    Listing listingFresh(long id) {
        return load(id, null);
    }

    /** Recent answer (listing-cache-ms); null when the listing does not exist. */
    Listing listing(long id) {
        Hit<Listing> hit = listingCache.get(id);
        if (hit != null && System.currentTimeMillis() - hit.at() < listingTtl) return hit.value() == ABSENT ? null : hit.value();
        return load(id, hit);
    }

    private Listing load(long id, Hit<Listing> previous) {
        long now = System.currentTimeMillis();
        Listing l;
        try {
            l = listings.apply(id);
        } catch (RuntimeException unavailable) {
            log.warn("Core listing lookup failed for listing {}: {}", id, unavailable.getClass().getSimpleName());
            Hit<Listing> old = previous != null ? previous : listingCache.get(id);
            if (old != null && now - old.at() < STALE_MS) return old.value() == ABSENT ? null : old.value();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "商品服务暂时不可用");
        }
        if (listingCache.size() > 50_000) listingCache.clear();
        listingCache.put(id, new Hit<>(l == null ? ABSENT : l, now));
        return l;
    }
}
