package com.starhub.im;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Local socket registry and cross-instance routing. Every instance has a random node id and listens
 * on its own Redis channel {prefix}node:{nodeId}. While a user has a socket on an instance, the
 * sorted set {prefix}route:{userId} holds that node id with an expiry score (refreshed every sweep,
 * removed when the user's last local socket closes). push() looks the recipients up, delivers to
 * local sockets directly and publishes one message per remote node. An instance that dies stops
 * refreshing and drops out within route-ttl-ms; its clients reconnect elsewhere and repair any gap
 * from MySQL, so a lost push is never a lost message.
 */
@Component
public class Router implements MessageListener {
    private static final Logger log = LoggerFactory.getLogger(Router.class);

    /** One open socket. Writes go through a ConcurrentWebSocketSessionDecorator (thread-safe, bounded). */
    static final class Conn {
        final WebSocketSession session;
        final long openedAt = System.currentTimeMillis();
        final AtomicLong lastSeen = new AtomicLong(openedAt);
        volatile long userId;
        volatile String sid;

        Conn(WebSocketSession session) {
            this.session = session;
        }

        boolean authenticated() {
            return sid != null;
        }

        void send(String frame) {
            try {
                if (session.isOpen()) session.sendMessage(new TextMessage(frame));
            } catch (IOException | RuntimeException broken) {
                close(CloseStatus.SESSION_NOT_RELIABLE);
            }
        }

        void close(CloseStatus status) {
            try {
                if (session.isOpen()) session.close(status);
            } catch (IOException ignored) {
                // already gone
            }
        }
    }

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String prefix;
    private final long routeTtl;
    final String nodeId;
    private final Map<Long, Set<Conn>> local = new ConcurrentHashMap<>();

    Router(StringRedisTemplate redis, ObjectMapper json, @Value("${starhub.im.redis-prefix}") String prefix,
           @Value("${starhub.im.route-ttl-ms}") long routeTtl) {
        this.redis = redis;
        this.json = json;
        this.prefix = prefix;
        this.routeTtl = routeTtl;
        byte[] random = new byte[6];
        new SecureRandom().nextBytes(random);
        this.nodeId = HexFormat.of().formatHex(random);
    }

    String channel(String node) {
        return prefix + "node:" + node;
    }

    private String route(long user) {
        return prefix + "route:" + user;
    }

    void register(Conn conn) {
        local.computeIfAbsent(conn.userId, u -> ConcurrentHashMap.newKeySet()).add(conn);
        refresh(conn.userId, System.currentTimeMillis());
    }

    void unregister(Conn conn) {
        if (!conn.authenticated()) return;
        Set<Conn> set = local.get(conn.userId);
        if (set == null) return;
        set.remove(conn);
        if (set.isEmpty()) {
            local.remove(conn.userId, set);
            try {
                redis.opsForZSet().remove(route(conn.userId), nodeId);
            } catch (RuntimeException redisDown) {
                // the entry expires by itself
            }
        }
    }

    private void refresh(long user, long now) {
        String key = route(user);
        redis.opsForZSet().add(key, nodeId, now + routeTtl);
        redis.opsForZSet().removeRangeByScore(key, Double.NEGATIVE_INFINITY, now);
        redis.expire(key, java.time.Duration.ofMillis(routeTtl * 2));
    }

    /** Keeps this node's routes alive for every locally connected user. */
    void refreshAll() {
        long now = System.currentTimeMillis();
        for (Long user : local.keySet()) {
            try {
                refresh(user, now);
            } catch (RuntimeException redisDown) {
                log.warn("Route refresh failed: {}", redisDown.getClass().getSimpleName());
                return;
            }
        }
    }

    Collection<Conn> connections() {
        List<Conn> all = new ArrayList<>();
        local.values().forEach(all::addAll);
        return all;
    }

    int connectionCount() {
        return local.values().stream().mapToInt(Set::size).sum();
    }

    /** Delivers a frame to every socket of the users, on any instance. Redis failures propagate. */
    void push(Collection<Long> users, String frame) {
        long now = System.currentTimeMillis();
        Map<String, List<Long>> byNode = new HashMap<>();
        for (Long user : users) {
            Set<String> nodes = redis.opsForZSet().rangeByScore(route(user), now, Double.POSITIVE_INFINITY);
            if (nodes == null) continue;
            for (String node : nodes) byNode.computeIfAbsent(node, n -> new ArrayList<>()).add(user);
        }
        for (var entry : byNode.entrySet()) {
            if (entry.getKey().equals(nodeId)) deliver(entry.getValue(), frame);
            else redis.convertAndSend(channel(entry.getKey()),
                    json.writeValueAsString(Map.of("users", entry.getValue(), "frame", frame)));
        }
    }

    void deliver(Collection<Long> users, String frame) {
        for (Long user : users) {
            Set<Conn> set = local.get(user);
            if (set != null) for (Conn c : set) c.send(frame);
        }
    }

    /** Redis pub/sub: frames for users connected to this node. */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        try {
            JsonNode envelope = json.readTree(new String(message.getBody(), StandardCharsets.UTF_8));
            List<Long> users = new ArrayList<>();
            envelope.path("users").forEach(u -> users.add(u.asLong()));
            deliver(users, envelope.path("frame").asString());
        } catch (RuntimeException broken) {
            log.warn("Ignored a malformed routed frame: {}", broken.getClass().getSimpleName());
        }
    }
}
