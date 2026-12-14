package com.starhub.marketing;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * The student's campus, taken from Core (the owner of app_user) and never from the request. The
 * answer is cached per user for five minutes; campus membership does not change in this demo.
 */
@Component
public class CampusLookup {
    private static final Logger log = LoggerFactory.getLogger(CampusLookup.class);
    static final long TTL_MS = 300_000;
    private record Entry(long campus, long expires) {}
    private final Function<String, CoreClient.Profile> core;
    private final Map<Long, Entry> cache = new ConcurrentHashMap<>();

    @Autowired
    CampusLookup(CoreClient client) {
        this((Function<String, CoreClient.Profile>) token -> {
            var response = client.me("Bearer " + token);
            return response == null ? null : response.data();
        });
    }

    CampusLookup(Function<String, CoreClient.Profile> core) {
        this.core = core;
    }

    long campus(StudentToken.Student student, String token) {
        Entry hit = cache.get(student.userId());
        long now = System.currentTimeMillis();
        if (hit != null && hit.expires() > now) return hit.campus();
        CoreClient.Profile profile = profile(student, token);
        if (cache.size() > 50_000) cache.clear();
        cache.put(student.userId(), new Entry(profile.campusId(), now + TTL_MS));
        return profile.campusId();
    }

    /** V0.13: the account name and campus, uncached (merchant applications and staff joins). */
    CoreClient.Profile profile(StudentToken.Student student, String token) {
        CoreClient.Profile profile;
        try {
            profile = core.apply(token);
        } catch (feign.FeignException.Unauthorized expired) {
            throw new ResponseStatusException(UNAUTHORIZED, "请重新登录");
        } catch (RuntimeException unavailable) {
            log.warn("Campus lookup failed for user {}: {}", student.userId(), unavailable.toString());
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "校区信息暂时不可用");
        }
        if (profile == null || profile.campusId() <= 0 || !Long.toString(student.userId()).equals(profile.id()))
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "校区信息暂时不可用");
        return profile;
    }
}
