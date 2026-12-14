package com.starhub.gateway.ratelimit;

import java.io.File;
import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The shared buckets on a throw-away redis-server (no persistence): atomic multi-rule check,
 * Retry-After, the session-backed user key, two limiter instances sharing one budget, and the three
 * fail modes against a port where nothing listens. Skipped when redis-server is not on PATH.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RateLimiterRedisTest {
    private Process server;
    private LettuceConnectionFactory factory;
    private ReactiveStringRedisTemplate redis;
    private final AtomicInteger campaigns = new AtomicInteger(100);

    private static String executable() {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator))
            for (String name : List.of("redis-server.exe", "redis-server")) {
                File f = new File(dir, name);
                if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
            }
        return null;
    }

    private static int freePort() throws Exception {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static LettuceConnectionFactory factory(int port, long timeoutMs) {
        var f = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", port),
                LettuceClientConfiguration.builder().commandTimeout(java.time.Duration.ofMillis(timeoutMs)).build());
        f.afterPropertiesSet();
        f.start();
        return f;
    }

    @BeforeAll
    void start() throws Exception {
        String exe = executable();
        assumeTrue(exe != null, "redis-server not on PATH");
        int port = freePort();
        server = new ProcessBuilder(exe, "--port", Integer.toString(port), "--bind", "127.0.0.1", "--save", "",
                "--appendonly", "no").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        factory = factory(port, 2000);
        redis = new ReactiveStringRedisTemplate(factory);
        for (int i = 0; ; i++) {
            try {
                redis.opsForValue().set("ping", "1").block();
                break;
            } catch (RuntimeException notYet) {
                if (i > 50) throw notYet;
                Thread.sleep(100);
            }
        }
    }

    @AfterAll
    void stop() {
        if (factory != null) factory.destroy();
        if (server != null) server.destroyForcibly();
    }

    private static List<RateLimitProperties.Rule> claimRules() {
        return List.of(
                RateLimiterTest.rule("claim-user", "POST", "/api/v1/marketing/campaigns/{campaign}/claims", "user", 2, 0.5),
                RateLimiterTest.rule("claim-campaign", "POST", "/api/v1/marketing/campaigns/{campaign}/claims", "campaign", 3, 0.5));
    }

    private RateLimiter.Decision call(RateLimiter limiter, String campaign, String auth, String ip) {
        return limiter.buckets("POST", "/api/v1/marketing/campaigns/" + campaign + "/claims",
                new java.net.InetSocketAddress("127.0.0.1", 1), List.of(ip), auth).flatMap(limiter::decide).block();
    }

    @Test
    void everyMatchingRuleMustHaveATokenAndRefusalsChargeNothing() {
        var limiter = new RateLimiter(RateLimiterTest.props("local", claimRules()), redis);
        String c = Integer.toString(campaigns.incrementAndGet());
        assertTrue(call(limiter, c, null, "198.51.100.1").allowed());
        assertTrue(call(limiter, c, null, "198.51.100.1").allowed());
        var refused = call(limiter, c, null, "198.51.100.1");
        assertFalse(refused.allowed());
        assertEquals("claim-user", refused.ruleId(), "anonymous callers are limited by IP under the user rule");
        assertTrue(refused.retryAfterMs() > 0 && refused.retryAfterMs() <= 2000, "Retry-After from the refill rate");
        assertFalse(refused.degraded());
        assertTrue(call(limiter, c, null, "198.51.100.2").allowed(), "the refused call did not spend the campaign bucket");
        var campaignFull = call(limiter, c, null, "198.51.100.3");
        assertFalse(campaignFull.allowed());
        assertEquals("claim-campaign", campaignFull.ruleId());
    }

    @Test
    void liveSessionsAreLimitedPerUserAndForgedOnesPerIp() {
        redis.opsForHash().put("starhub:v2:sid:aaaaaaaa-0000-0000-0000-000000000001", "uid", "7").block();
        var limiter = new RateLimiter(RateLimiterTest.props("local", claimRules().subList(0, 1)), redis);
        String c = Integer.toString(campaigns.incrementAndGet());
        String live = RateLimiterTest.token("{\"sub\":\"7\",\"sid\":\"aaaaaaaa-0000-0000-0000-000000000001\"}");
        String forged = RateLimiterTest.token("{\"sub\":\"8\",\"sid\":\"aaaaaaaa-0000-0000-0000-000000000001\"}");
        var buckets = limiter.buckets("POST", "/api/v1/marketing/campaigns/" + c + "/claims",
                new java.net.InetSocketAddress("127.0.0.1", 1), List.of("198.51.100.9"), live).block();
        assertEquals("starhub:rl:{gw}:claim-user:u:7", buckets.getFirst().redisKey());
        assertTrue(call(limiter, c, live, "198.51.100.10").allowed());
        assertTrue(call(limiter, c, live, "198.51.100.11").allowed(), "changing IP does not reset the user's bucket");
        assertFalse(call(limiter, c, live, "198.51.100.12").allowed());
        var forgedBuckets = limiter.buckets("POST", "/api/v1/marketing/campaigns/" + c + "/claims",
                new java.net.InetSocketAddress("127.0.0.1", 1), List.of("198.51.100.13"), forged).block();
        assertEquals("starhub:rl:{gw}:claim-user:ip:198.51.100.13", forgedBuckets.getFirst().redisKey(),
                "a token naming another user than its session cannot spend that user's bucket");
    }

    @Test
    void twoGatewayInstancesShareOneBudgetUnderConcurrency() throws Exception {
        var rules = List.of(RateLimiterTest.rule("claim-campaign", "POST", "/api/v1/marketing/campaigns/{campaign}/claims",
                "campaign", 50, 0.001));
        var a = new RateLimiter(RateLimiterTest.props("local", rules), redis);
        var b = new RateLimiter(RateLimiterTest.props("local", rules), redis);
        String c = Integer.toString(campaigns.incrementAndGet());
        var pool = Executors.newFixedThreadPool(16);
        List<Future<RateLimiter.Decision>> runs = new java.util.ArrayList<>();
        for (int i = 0; i < 200; i++) {
            var limiter = i % 2 == 0 ? a : b;
            int n = i;
            runs.add(pool.submit(() -> call(limiter, c, null, "198.51.100." + (n % 250))));
        }
        int allowed = 0;
        for (var r : runs) if (r.get(30, TimeUnit.SECONDS).allowed()) allowed++;
        pool.shutdown();
        assertEquals(50, allowed, "exactly the capacity across both instances");
    }

    @Test
    void failModesWhenRedisIsUnreachable() throws Exception {
        var dead = factory(freePort(), 100);
        try {
            var down = new ReactiveStringRedisTemplate(dead);
            var rules = List.of(RateLimiterTest.rule("claim-ip", "POST", "/api/v1/marketing/campaigns/{campaign}/claims", "ip", 1, 0.01));
            var local = new RateLimiter(RateLimiterTest.props("local", rules), down);
            var first = call(local, "1", null, "198.51.100.20");
            assertTrue(first.allowed());
            assertTrue(first.degraded());
            assertFalse(call(local, "1", null, "198.51.100.20").allowed(), "local buckets still limit");
            var open = new RateLimiter(RateLimiterTest.props("open", rules), down);
            assertTrue(call(open, "1", null, "198.51.100.20").allowed());
            assertTrue(call(open, "1", null, "198.51.100.20").allowed());
            var closed = new RateLimiter(RateLimiterTest.props("closed", rules), down);
            var refused = call(closed, "1", null, "198.51.100.20");
            assertFalse(refused.allowed());
            assertTrue(refused.unavailable());
        } finally {
            dead.destroy();
        }
    }

    @Test
    void filterAnswers429WithRetryAfterAndTheErrorEnvelope() {
        var rules = List.of(RateLimiterTest.rule("redeem-ip", "POST", "/api/v1/merchant/vouchers/{action}", "ip", 1, 0.2));
        var filter = new RateLimitFilter(new RateLimiter(RateLimiterTest.props("local", rules), redis));
        AtomicInteger passed = new AtomicInteger();
        GatewayFilterChain chain = exchange -> {
            passed.incrementAndGet();
            return Mono.empty();
        };
        String ip = "198.51.100." + campaigns.incrementAndGet() % 250;
        var first = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/merchant/vouchers/redeem")
                .remoteAddress(new java.net.InetSocketAddress("127.0.0.1", 1)).header("X-Forwarded-For", ip));
        filter.filter(first, chain).block();
        assertEquals(1, passed.get());
        var second = MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/merchant/vouchers/redeem")
                .remoteAddress(new java.net.InetSocketAddress("127.0.0.1", 1)).header("X-Forwarded-For", ip));
        filter.filter(second, chain).block();
        assertEquals(1, passed.get(), "the route was not called");
        assertEquals(429, second.getResponse().getStatusCode().value());
        long retry = Long.parseLong(second.getResponse().getHeaders().getFirst("Retry-After"));
        assertTrue(retry >= 1 && retry <= 5);
        String body = second.getResponse().getBodyAsString().block();
        assertTrue(body.contains("\"code\":429") && body.contains("RATE_LIMITED") && body.contains("requestId"), body);
        var other = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/listings")
                .remoteAddress(new java.net.InetSocketAddress("127.0.0.1", 1)));
        filter.filter(other, chain).block();
        assertEquals(2, passed.get(), "unmatched paths are never limited");
    }
}
