package com.starhub.marketing;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Per-shop limit of redemption commands (V0.8). The gateway limits per staff member and per IP before
 * the token is even checked; the shop is only trustworthy after the membership check, so this last
 * dimension lives here. Fixed window in Redis shared by all marketing instances. Correctness never
 * depends on it (the redemption transaction does), so when Redis fails it lets requests through by
 * default ({@code fail: open}); {@code closed} refuses with 503 instead.
 */
@Component
public class ShopLimiter {
    private static final Logger log = LoggerFactory.getLogger(ShopLimiter.class);
    private static final DefaultRedisScript<Long> WINDOW = new DefaultRedisScript<>("""
        local n = redis.call('INCR', KEYS[1])
        if n == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
        if n > tonumber(ARGV[2]) then
          local ttl = redis.call('PTTL', KEYS[1])
          if ttl < 0 then redis.call('PEXPIRE', KEYS[1], ARGV[1]); ttl = tonumber(ARGV[1]) end
          return ttl
        end
        return -1
        """, Long.class);
    private final StringRedisTemplate redis;
    private final int limit;
    private final long windowMs;
    private final boolean failOpen;

    ShopLimiter(StringRedisTemplate redis, @Value("${starhub.marketing.redeem.shop-limit:30}") int limit,
                @Value("${starhub.marketing.redeem.shop-window-ms:1000}") long windowMs,
                @Value("${starhub.marketing.redeem.limit-fail:open}") String fail) {
        this.redis = redis;
        this.limit = limit;
        this.windowMs = Math.max(100, windowMs);
        this.failOpen = !"closed".equalsIgnoreCase(fail);
    }

    /** -1 when allowed, otherwise the whole seconds to wait (at least 1). -2: limiter unavailable and fail closed. */
    long acquire(String shopId) {
        if (limit <= 0) return -1;
        try {
            Long wait = redis.execute(WINDOW, List.of("starhub:rl:{shop:" + shopId + "}:redeem"),
                    Long.toString(windowMs), Integer.toString(limit));
            if (wait == null || wait < 0) return -1;
            return Math.max(1, (wait + 999) / 1000);
        } catch (RuntimeException redisDown) {
            log.warn("Shop limiter unavailable ({}): {}", failOpen ? "allowing" : "refusing", redisDown.toString());
            return failOpen ? -1 : -2;
        }
    }
}
