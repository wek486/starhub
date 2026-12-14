package com.starhub.gateway.ratelimit;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Gateway rate limiting (V0.8), bound from {@code starhub.ratelimit.*} (application.yml, or Nacos in
 * nacos mode). Every matching rule is checked; a request passes only if all of its buckets have a
 * token, and then one token is taken from each, atomically, in the shared Redis.
 *
 * @param enabled        false turns the whole filter off (used for the limiter on/off load comparison)
 * @param failMode       what happens when Redis cannot be reached within redisTimeoutMs:
 *                       {@code local} (default) per-instance buckets with the same rules,
 *                       {@code open} lets everything through, {@code closed} answers 503
 * @param trustedProxies remote addresses whose X-Forwarded-For is believed (exact IPs). Empty in a
 *                       production edge deployment unless a known proxy fronts the gateway.
 * @param redisTimeoutMs budget for the Redis round trip before failMode applies
 * @param sessionCacheMs how long a sid → user lookup is cached in memory
 * @param rules          ordered rules; see {@link Rule}
 */
@ConfigurationProperties("starhub.ratelimit")
public record RateLimitProperties(@DefaultValue("true") boolean enabled, @DefaultValue("local") String failMode,
                                  @DefaultValue({"127.0.0.1", "0:0:0:0:0:0:0:1"}) List<String> trustedProxies,
                                  @DefaultValue("200") long redisTimeoutMs, @DefaultValue("30000") long sessionCacheMs,
                                  @DefaultValue List<Rule> rules) {

    /**
     * @param id            stable name, part of the Redis key and of the 429 body
     * @param method        HTTP method, or {@code *}
     * @param path          Spring PathPattern; {@code {campaign}} names the campaign variable
     * @param key           {@code user} (session user, IP for anonymous callers), {@code ip},
     *                      {@code campaign} (path variable) or {@code global}
     * @param capacity      bucket size (burst)
     * @param ratePerSecond refill speed
     */
    public record Rule(String id, @DefaultValue("*") String method, String path, @DefaultValue("user") String key,
                       double capacity, double ratePerSecond) {}
}
