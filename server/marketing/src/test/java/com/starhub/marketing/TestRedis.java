package com.starhub.marketing;

import java.io.File;
import java.net.ServerSocket;
import java.util.List;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/** A throw-away redis-server on a free loopback port without persistence; null when not on PATH. */
final class TestRedis implements AutoCloseable {
    private final Process server;
    private final LettuceConnectionFactory factory;
    final StringRedisTemplate redis;

    static String executable() {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
            for (String name : List.of("redis-server.exe", "redis-server")) {
                File f = new File(dir, name);
                if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
            }
        }
        return null;
    }

    TestRedis(String exe) throws Exception {
        int port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        server = new ProcessBuilder(exe, "--port", Integer.toString(port), "--bind", "127.0.0.1", "--save", "",
                "--appendonly", "no").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", port));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        for (int i = 0; ; i++) {
            try {
                if ("PONG".equals(redis.execute((org.springframework.data.redis.core.RedisCallback<String>) c -> c.ping())))
                    break;
            } catch (RuntimeException notYet) {
                if (i > 50) throw notYet;
            }
            Thread.sleep(100);
        }
    }

    @Override
    public void close() {
        factory.destroy();
        server.destroyForcibly();
    }
}
