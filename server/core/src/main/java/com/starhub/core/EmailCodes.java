package com.starhub.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * V0.24 six-digit email codes in Redis: one live code per (purpose, account), 10 minutes, 5 guesses,
 * a 60 s resend cooldown and 10 codes per account per day. Only a salted digest of the code is stored.
 */
@Component
class EmailCodes {
    static final int TTL_SECONDS = 600, COOLDOWN_SECONDS = 60, DAILY = 10, TRIES = 5;
    private static final String PREFIX = "starhub:v2:mail:";
    private final StringRedisTemplate redis;
    private final SecureRandom random = new SecureRandom();

    EmailCodes(StringRedisTemplate redis) { this.redis = redis; }

    static String normalize(String email) {
        if (email == null) return null;
        String e = email.strip().toLowerCase(Locale.ROOT);
        if (e.length() > 254 || !e.matches("[a-z0-9._%+-]{1,64}@[a-z0-9-]+(\\.[a-z0-9-]+)*\\.[a-z]{2,24}")) return null;
        return e;
    }

    static String mask(String email) {
        if (email == null) return null;
        int at = email.indexOf('@');
        if (at <= 0) return "***";
        String name = email.substring(0, at);
        return (name.length() <= 2 ? name.charAt(0) + "*" : name.charAt(0) + "***" + name.charAt(name.length() - 1)) + email.substring(at);
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static final DefaultRedisScript<Long> ISSUE = new DefaultRedisScript<>("""
            if redis.call('EXISTS',KEYS[2])==1 then return -1 end
            local n=redis.call('INCR',KEYS[3])
            if n==1 then redis.call('EXPIRE',KEYS[3],86400) end
            if n>tonumber(ARGV[5]) then return -2 end
            redis.call('DEL',KEYS[1])
            redis.call('HSET',KEYS[1],'email',ARGV[1],'digest',ARGV[2],'tries','0')
            redis.call('EXPIRE',KEYS[1],ARGV[3])
            redis.call('SET',KEYS[2],'1','EX',ARGV[4])
            return 1
            """, Long.class);

    /** Stores a new code for this account and purpose; returns the plain code for the mail body. */
    String issue(String purpose, long user, String email) {
        String code = String.format("%06d", random.nextInt(1_000_000));
        String key = PREFIX + purpose + ":" + user;
        Long r = redis.execute(ISSUE, List.of(key, key + ":cool", PREFIX + "day:" + user),
                email, digest(key + "|" + email + "|" + code), Integer.toString(TTL_SECONDS),
                Integer.toString(COOLDOWN_SECONDS), Integer.toString(DAILY));
        if (r != null && r == -1) throw new ResponseStatusException(TOO_MANY_REQUESTS, "验证码已发送，请 60 秒后再试");
        if (r != null && r == -2) throw new ResponseStatusException(TOO_MANY_REQUESTS, "今天发送的验证码太多了，请明天再试");
        return code;
    }

    /** Lets the caller undo a code whose mail could not be sent, so the user can retry at once. */
    void cancel(String purpose, long user) {
        String key = PREFIX + purpose + ":" + user;
        redis.delete(List.of(key, key + ":cool"));
    }

    private static final DefaultRedisScript<String> VERIFY = new DefaultRedisScript<>("""
            local email=redis.call('HGET',KEYS[1],'email')
            if not email then return '' end
            if ARGV[2]~='' and email~=ARGV[2] then return '' end
            if redis.call('HGET',KEYS[1],'digest')==ARGV[1] then
              redis.call('DEL',KEYS[1])
              return email
            end
            local tries=redis.call('HINCRBY',KEYS[1],'tries',1)
            if tries>=tonumber(ARGV[3]) then redis.call('DEL',KEYS[1]) end
            return ''
            """, String.class);

    /**
     * Consumes the code. expectedEmail (may be null) must equal the address the code was sent to.
     * Returns that address; 400 for a wrong, used or expired code (five wrong guesses burn it).
     */
    String verify(String purpose, long user, String code, String expectedEmail) {
        if (code == null || !code.matches("\\d{6}")) throw wrong();
        String key = PREFIX + purpose + ":" + user;
        String stored = redis.opsForHash().get(key, "email") instanceof String s ? s : "";
        String probe = digest(key + "|" + stored + "|" + code);
        String result = redis.execute(VERIFY, List.of(key), probe,
                expectedEmail == null ? "" : expectedEmail, Integer.toString(TRIES));
        if (result == null || result.isEmpty()) throw wrong();
        return result;
    }

    private static ResponseStatusException wrong() {
        return new ResponseStatusException(BAD_REQUEST, "验证码错误或已过期");
    }
}
