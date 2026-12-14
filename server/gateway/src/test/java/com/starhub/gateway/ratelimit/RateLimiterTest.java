package com.starhub.gateway.ratelimit;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Pure parts of the limiter: client address, unverified token claims, rule matching, local buckets. */
class RateLimiterTest {
    static RateLimitProperties.Rule rule(String id, String method, String path, String key, double cap, double rate) {
        return new RateLimitProperties.Rule(id, method, path, key, cap, rate);
    }

    static RateLimitProperties props(String failMode, List<RateLimitProperties.Rule> rules) {
        return new RateLimitProperties(true, failMode, List.of("127.0.0.1", "::1"), 200, 30_000, rules);
    }

    static String token(String payload) {
        var enc = Base64.getUrlEncoder().withoutPadding();
        return "Bearer " + enc.encodeToString("{\"alg\":\"HS256\"}".getBytes()) + "."
                + enc.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    private final RateLimiter limiter = new RateLimiter(props("local", List.of(
            rule("claim-ip", "POST", "/api/v1/marketing/campaigns/{campaign}/claims", "ip", 2, 1),
            rule("claim-campaign", "POST", "/api/v1/marketing/campaigns/{campaign}/claims", "campaign", 3, 1))), null);

    private static InetSocketAddress peer(String ip) {
        return new InetSocketAddress(ip, 50000);
    }

    @Test
    void forwardedForIsOnlyBelievedFromTrustedProxies() {
        assertEquals("203.0.113.9", limiter.clientIp(peer("203.0.113.9"), List.of("1.1.1.1")), "untrusted peer: header ignored");
        assertEquals("198.51.100.7", limiter.clientIp(peer("127.0.0.1"), List.of("1.1.1.1, 198.51.100.7")),
                "right-most untrusted hop; the left part is client-written");
        assertEquals("198.51.100.7", limiter.clientIp(peer("127.0.0.1"), List.of("198.51.100.7, 127.0.0.1")));
        assertEquals("127.0.0.1", limiter.clientIp(peer("127.0.0.1"), List.of("not-an-ip")), "garbage falls back to the peer");
        assertEquals("0:0:0:0:0:0:0:1", limiter.clientIp(peer("::1"), List.of()));
        assertEquals("2001:db8:0:0:0:0:0:1", limiter.clientIp(peer("::1"), List.of("2001:db8::1")));
        assertEquals("127.0.0.1", limiter.clientIp(peer("127.0.0.1"), null));
    }

    @Test
    void tokenClaimsAreReadButNeverTrustedAlone() {
        assertArrayEquals(new String[]{"0b6c8a8e-1111-2222-3333-444455556666", "42"},
                RateLimiter.claims(token("{\"sub\":\"42\",\"sid\":\"0b6c8a8e-1111-2222-3333-444455556666\",\"aud\":\"student\"}")));
        assertNull(RateLimiter.claims(token("{\"sub\":\"42\"}")));
        assertNull(RateLimiter.claims(token("{\"sub\":\"x\",\"sid\":\"abcdefgh\"}")));
        assertNull(RateLimiter.claims("Bearer not.a"));
        assertNull(RateLimiter.claims(null));
        assertNull(RateLimiter.claims("Basic abc"));
    }

    @Test
    void rulesMatchByMethodAndPathAndExtractTheCampaign() {
        var buckets = limiter.buckets("POST", "/api/v1/marketing/campaigns/77/claims", peer("127.0.0.1"),
                List.of("198.51.100.7"), null).block();
        assertEquals(2, buckets.size());
        assertEquals("starhub:rl:{gw}:claim-ip:ip:198.51.100.7", buckets.get(0).redisKey());
        assertEquals("starhub:rl:{gw}:claim-campaign:c:77", buckets.get(1).redisKey());
        assertTrue(limiter.buckets("GET", "/api/v1/marketing/campaigns/77/claims", peer("127.0.0.1"), null, null)
                .block().isEmpty());
        assertTrue(limiter.buckets("POST", "/api/v1/listings", peer("127.0.0.1"), null, null).block().isEmpty());
    }

    @Test
    void localFallbackIsAllOrNothingAndRefills() {
        var a = new RateLimiter.Bucket("a", "k", 1, 1);
        var b = new RateLimiter.Bucket("b", "k", 2, 1);
        long t = 1_000_000;
        assertTrue(limiter.local(List.of(a, b), t).allowed());
        var refused = limiter.local(List.of(a, b), t);
        assertFalse(refused.allowed());
        assertEquals("a", refused.ruleId());
        assertEquals(1000, refused.retryAfterMs());
        assertTrue(refused.degraded());
        assertTrue(limiter.local(List.of(b), t).allowed(), "b was not charged by the refused request");
        assertFalse(limiter.local(List.of(b), t).allowed());
        assertTrue(limiter.local(List.of(a, b), t + 1000).allowed(), "refilled after one second");
    }

    @Test
    void invalidRulesAreRejectedAtStartup() {
        assertThrows(IllegalArgumentException.class, () -> new RateLimiter(props("local",
                List.of(rule("x", "POST", "/a", "header", 1, 1))), null));
        assertThrows(IllegalArgumentException.class, () -> new RateLimiter(props("local",
                List.of(rule("x", "POST", "/a", "ip", 0, 1))), null));
    }

    @Test
    void refusalBodyUsesThePlatformEnvelope() {
        var d = new RateLimiter.Decision(false, "claim-user", 1500, false, false);
        String body = RateLimitFilter.body(d, "rid-1");
        assertTrue(body.startsWith("{\"code\":429,"));
        assertTrue(body.contains("\"reason\":\"RATE_LIMITED\""));
        assertTrue(body.contains("\"rule\":\"claim-user\""));
        assertTrue(body.contains("\"requestId\":\"rid-1\""));
        assertEquals(2, RateLimitFilter.retryAfterSeconds(1500));
        assertEquals(1, RateLimitFilter.retryAfterSeconds(1));
        assertTrue(RateLimitFilter.body(new RateLimiter.Decision(false, null, 1000, true, true), "r").contains("\"code\":503"));
    }
}
