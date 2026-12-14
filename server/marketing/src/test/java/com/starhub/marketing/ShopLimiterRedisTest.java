package com.starhub.marketing;

import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Per-shop redemption limit against a real throw-away redis-server, shared by two limiter instances. */
class ShopLimiterRedisTest {
    static TestRedis server;

    @BeforeAll
    static void start() throws Exception {
        String exe = TestRedis.executable();
        assumeTrue(exe != null, "redis-server not on PATH");
        server = new TestRedis(exe);
    }

    @AfterAll
    static void stop() {
        if (server != null) server.close();
    }

    @Test
    void twoInstancesShareOneShopWindowAndOtherShopsAreIndependent() throws Exception {
        var a = new ShopLimiter(server.redis, 30, 2000, "open");
        var b = new ShopLimiter(server.redis, 30, 2000, "open");
        String shop = "s" + System.nanoTime();
        var pool = Executors.newFixedThreadPool(16);
        try {
            List<Future<Long>> results = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                ShopLimiter limiter = i % 2 == 0 ? a : b;
                results.add(pool.submit(() -> limiter.acquire(shop)));
            }
            int allowed = 0, limited = 0;
            for (var f : results) {
                long wait = f.get(10, TimeUnit.SECONDS);
                if (wait == -1) allowed++;
                else {
                    assertTrue(wait >= 1 && wait <= 2, "Retry-After in whole seconds within the window: " + wait);
                    limited++;
                }
            }
            assertEquals(30, allowed, "exactly the shop budget across both instances");
            assertEquals(70, limited);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(-1, a.acquire("other" + System.nanoTime()), "another shop has its own window");
    }

    @Test
    void windowResets() throws Exception {
        var limiter = new ShopLimiter(server.redis, 2, 300, "open");
        String shop = "r" + System.nanoTime();
        assertEquals(-1, limiter.acquire(shop));
        assertEquals(-1, limiter.acquire(shop));
        assertEquals(1, limiter.acquire(shop), "sub-second wait rounds up to 1 s");
        Thread.sleep(450);
        assertEquals(-1, limiter.acquire(shop));
    }

    @Test
    void zeroLimitDisablesTheLimiter() {
        var limiter = new ShopLimiter(server.redis, 0, 1000, "open");
        for (int i = 0; i < 50; i++) assertEquals(-1, limiter.acquire("z"));
    }

    @Test
    void unreachableRedisFailsOpenByDefaultOrClosedWhenConfigured() throws Exception {
        int dead;
        try (var socket = new ServerSocket(0)) {
            dead = socket.getLocalPort();
        }
        var factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", dead),
                LettuceClientConfiguration.builder().commandTimeout(java.time.Duration.ofMillis(500)).build());
        factory.afterPropertiesSet();
        factory.start();
        try {
            var redis = new StringRedisTemplate(factory);
            assertEquals(-1, new ShopLimiter(redis, 5, 1000, "open").acquire("1"), "open: correctness never depends on it");
            assertEquals(-2, new ShopLimiter(redis, 5, 1000, "closed").acquire("1"), "closed: 503 to the caller");
        } finally {
            factory.destroy();
        }
    }
}
