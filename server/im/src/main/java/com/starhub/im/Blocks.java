package com.starhub.im;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * V0.24 block list check against Core (the owner of user_block). Answers are cached for
 * starhub.im.block-cache-ms. While Core is unreachable an answer up to ten minutes old is reused; with no
 * answer at all a message goes through (a short Core outage must not stop every chat) and is logged.
 */
@Component
class Blocks {
    private static final Logger log = LoggerFactory.getLogger(Blocks.class);
    static final long STALE_MS = 600_000;
    private final CoreClient core;
    private final String key;
    private final long ttl;
    private record Hit(boolean blocked, long at) {}
    private final Map<String, Hit> cache = new ConcurrentHashMap<>();

    Blocks(CoreClient core, @Value("${STARHUB_INTERNAL_KEY}") String key, @Value("${starhub.im.block-cache-ms:5000}") long ttl) {
        this.core = core;
        this.key = key;
        this.ttl = ttl;
    }

    boolean between(long a, long b) {
        String pair = Math.min(a, b) + ":" + Math.max(a, b);
        long now = System.currentTimeMillis();
        Hit hit = cache.get(pair);
        if (hit != null && now - hit.at() < ttl) return hit.blocked();
        try {
            var r = core.blocks(key, a, b);
            boolean blocked = r != null && r.data() != null && r.data().blocked();
            if (cache.size() > 50_000) cache.clear();
            cache.put(pair, new Hit(blocked, now));
            return blocked;
        } catch (RuntimeException unavailable) {
            log.warn("Core block lookup failed: {}", unavailable.getClass().getSimpleName());
            return hit != null && now - hit.at() < STALE_MS && hit.blocked();
        }
    }
}
