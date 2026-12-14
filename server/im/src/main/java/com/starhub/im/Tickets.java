package com.starhub.im;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Short-lived one-time socket tickets. An authenticated HTTP call (Core access token, live device
 * session) gets a random 256-bit ticket; Redis keeps only its SHA-256 for ticket-ttl-ms. The first
 * socket frame presents it and GETDEL consumes it, so it cannot be replayed, and the long-lived
 * access token never appears in a socket URL, frame or log. Consumption re-checks the device session.
 */
@Component
class Tickets {
    private final StringRedisTemplate redis;
    private final String prefix;
    private final long ttlMs;
    private final SecureRandom random = new SecureRandom();

    Tickets(StringRedisTemplate redis, @Value("${starhub.im.redis-prefix}") String prefix,
            @Value("${starhub.im.ticket-ttl-ms}") long ttlMs) {
        this.redis = redis;
        this.prefix = prefix;
        this.ttlMs = ttlMs;
    }

    long ttlMs() {
        return ttlMs;
    }

    String issue(StudentToken.Student student) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        redis.opsForValue().set(prefix + "ticket:" + Chats.sha256(ticket), student.userId() + ":" + student.sid(),
                Duration.ofMillis(ttlMs));
        return ticket;
    }

    /** The ticket's owner when it is valid, unused and its device session still exists; otherwise null. */
    StudentToken.Student consume(String ticket) {
        if (ticket == null || !ticket.matches("[A-Za-z0-9_-]{43}")) return null;
        String value = redis.opsForValue().getAndDelete(prefix + "ticket:" + Chats.sha256(ticket));
        if (value == null) return null;
        int colon = value.indexOf(':');
        String user = value.substring(0, colon), sid = value.substring(colon + 1);
        Object owner = redis.opsForHash().get(StudentToken.SESSION_PREFIX + sid, "uid");
        return user.equals(owner) ? new StudentToken.Student(Long.parseLong(user), sid) : null;
    }
}
