package com.starhub.core;

import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import com.starhub.common.ApiResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * V0.14 QR sign-in for the desktop client and the web page, confirmed on a phone that is already
 * signed in (mini program or H5).
 *
 * The desktop creates a ticket and gets two random values: the code, which goes into the QR image,
 * and a secret, which never leaves the desktop. The phone scans the code (PENDING -> SCANNED, bound
 * to that account) and confirms (CONFIRMED) or declines (REJECTED). The desktop polls with code and
 * secret; the poll that sees CONFIRMED atomically moves the ticket to CONSUMED and is the only one
 * that receives a session. Redis keeps only hashes of both values. A ticket lives ttl-seconds from
 * creation; an expired or consumed code can never be redeemed again, so a photographed QR is useless
 * without the secret, and a replayed poll gets 410.
 */
@RestController
@RequestMapping("/api/v1/auth/qr")
class QrLogin {
    private static final String PREFIX = "starhub:v2:qr:";
    private static final String DEFAULT_DEVICE = "电脑";
    private final StringRedisTemplate redis;
    private final SessionStore sessions;
    private final StudentMapper users;
    private final AuthController auth;
    private final NoticeCenter notices;
    private final LoginAudit audit;
    private final long ttlSeconds;
    private final SecureRandom random = new SecureRandom();

    QrLogin(StringRedisTemplate redis, SessionStore sessions, StudentMapper users, AuthController auth,
            NoticeCenter notices, LoginAudit audit, @Value("${starhub.qr.ttl-seconds:120}") long ttlSeconds) {
        this.audit = audit;
        if (ttlSeconds < 2 || ttlSeconds > 600) throw new IllegalArgumentException("starhub.qr.ttl-seconds");
        this.redis = redis;
        this.sessions = sessions;
        this.users = users;
        this.auth = auth;
        this.notices = notices;
        this.ttlSeconds = ttlSeconds;
    }

    record Start(String device) {}
    record Ticket(String code, String secret, long expiresIn, Instant expiresAt) {}
    record Poll(String code, String secret) {}
    record Status(String state, String scannedBy, AuthController.Grant grant) {}
    record Scan(String code) {}
    record Scanned(String device, Instant expiresAt) {}
    record Confirm(String code, Boolean approve) {}

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private String random(int bytes) {
        byte[] b = new byte[bytes];
        random.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    static String code(String value) {
        if (value == null || !value.matches("[0-9a-f]{32}")) throw new ResponseStatusException(BAD_REQUEST, "二维码无效");
        return value;
    }

    static String device(String value) {
        String d = value == null ? "" : value.strip();
        return d.isEmpty() || d.length() > 40 || d.chars().anyMatch(Character::isISOControl) ? DEFAULT_DEVICE : d;
    }

    /** "student1" -> "st***1": the desktop learns that someone scanned, not who exactly. */
    static String mask(String username) {
        if (username == null || username.isEmpty()) return "";
        if (username.length() <= 4) return username.charAt(0) + "***";
        return username.substring(0, 2) + "***" + username.charAt(username.length() - 1);
    }

    private static ResponseStatusException gone(String status) {
        return new ResponseStatusException(GONE, "USED".equals(status) ? "二维码已使用，请刷新" : "二维码已过期，请刷新");
    }

    @PostMapping
    ApiResponse<Ticket> start(@RequestBody(required = false) Start form, @RequestAttribute String requestId) {
        String code = random(16), secret = random(32);
        long now = System.currentTimeMillis();
        redis.execute(new DefaultRedisScript<>("""
                redis.call('HSET',KEYS[1],'state','PENDING','secret',ARGV[1],'device',ARGV[2],'created',ARGV[3])
                redis.call('PEXPIRE',KEYS[1],ARGV[4])
                return 1
                """, Long.class), List.of(PREFIX + hash(code)), hash(secret), device(form == null ? null : form.device()),
                Long.toString(now), Long.toString(ttlSeconds * 1000));
        return ApiResponse.ok(new Ticket(code, secret, ttlSeconds, Instant.ofEpochMilli(now + ttlSeconds * 1000)), requestId);
    }

    private static final DefaultRedisScript<List> POLL = new DefaultRedisScript<>("""
            local v=redis.call('HMGET',KEYS[1],'state','secret','uid','name')
            if not v[1] or v[2]~=ARGV[1] then return {'GONE'} end
            if v[1]=='CONFIRMED' then
              redis.call('HSET',KEYS[1],'state','CONSUMED')
              return {'CONFIRMED',v[3]}
            end
            if v[1]=='CONSUMED' then return {'USED'} end
            if v[1]=='SCANNED' then return {'SCANNED',v[4]} end
            return {v[1]}
            """, List.class);

    @PostMapping("/poll")
    ApiResponse<Status> poll(@RequestBody Poll form, jakarta.servlet.http.HttpServletRequest request,
                             HttpServletResponse response, @RequestAttribute String requestId) {
        String code = code(form == null ? null : form.code());
        if (form.secret() == null || !form.secret().matches("[0-9a-f]{64}")) throw new ResponseStatusException(BAD_REQUEST, "二维码无效");
        String key = PREFIX + hash(code);
        @SuppressWarnings("unchecked")
        List<Object> r = redis.execute(POLL, List.of(key), hash(form.secret()));
        String state = (String) r.getFirst();
        switch (state) {
            case "GONE", "USED" -> throw gone(state);
            case "CONFIRMED" -> {
                long user = Long.parseLong((String) r.get(1));
                var account = users.byId(user);
                if (account == null || !account.active()) throw SessionStore.unauthorized();
                String device = Objects.requireNonNullElse((String) redis.opsForHash().get(key, "device"), DEFAULT_DEVICE);
                String network = ClientNetwork.of(request);
                var tokens = sessions.open(user, device, "QR", network);
                audit.succeeded(user, tokens.session().sid(), "QR", device, network);
                return ApiResponse.ok(new Status("CONFIRMED", null, auth.grant(tokens, response)), requestId);
            }
            case "SCANNED" -> { return ApiResponse.ok(new Status("SCANNED", (String) r.get(1), null), requestId); }
            default -> { return ApiResponse.ok(new Status(state, null, null), requestId); }
        }
    }

    private static final DefaultRedisScript<String> SCAN = new DefaultRedisScript<>("""
            local s=redis.call('HGET',KEYS[1],'state')
            if not s then return 'GONE' end
            if s=='CONSUMED' then return 'USED' end
            if s=='PENDING' then
              redis.call('HSET',KEYS[1],'state','SCANNED','uid',ARGV[1],'name',ARGV[2])
              return 'OK'
            end
            if s=='SCANNED' and redis.call('HGET',KEYS[1],'uid')==ARGV[1] then return 'OK' end
            if s=='REJECTED' then return 'GONE' end
            return 'TAKEN'
            """, String.class);

    @PostMapping("/scan")
    ApiResponse<Scanned> scan(@AuthenticationPrincipal StudentSession student, @RequestBody Scan form,
                              @RequestAttribute String requestId) {
        String key = PREFIX + hash(code(form == null ? null : form.code()));
        var account = users.byId(student.userId());
        if (account == null || !account.active()) throw SessionStore.unauthorized();
        String r = redis.execute(SCAN, List.of(key), Long.toString(student.userId()), mask(account.username()));
        switch (r) {
            case "GONE", "USED" -> throw gone(r);
            case "TAKEN" -> throw new ResponseStatusException(CONFLICT, "二维码已被其他账号扫描");
            default -> {}
        }
        var values = redis.opsForHash().multiGet(key, List.of("device", "created"));
        String created = (String) values.get(1);
        return ApiResponse.ok(new Scanned(Objects.requireNonNullElse((String) values.get(0), DEFAULT_DEVICE),
                created == null ? null : Instant.ofEpochMilli(Long.parseLong(created) + ttlSeconds * 1000)), requestId);
    }

    private static final DefaultRedisScript<String> CONFIRM = new DefaultRedisScript<>("""
            local s=redis.call('HGET',KEYS[1],'state')
            if not s then return 'GONE' end
            if s=='CONSUMED' then return 'USED' end
            if s=='PENDING' then return 'NOSCAN' end
            if redis.call('HGET',KEYS[1],'uid')~=ARGV[1] then return 'TAKEN' end
            local want = ARGV[2]=='1' and 'CONFIRMED' or 'REJECTED'
            if s=='SCANNED' then redis.call('HSET',KEYS[1],'state',want) return want end
            if s==want then return want end
            return 'STATE'
            """, String.class);

    @PostMapping("/confirm")
    ApiResponse<Status> confirm(@AuthenticationPrincipal StudentSession student, @RequestBody Confirm form,
                                @RequestAttribute String requestId) {
        String key = PREFIX + hash(code(form == null ? null : form.code()));
        if (form.approve() == null) throw new ResponseStatusException(BAD_REQUEST, "请选择确认或取消");
        String r = redis.execute(CONFIRM, List.of(key), Long.toString(student.userId()), form.approve() ? "1" : "0");
        return switch (r) {
            case "GONE", "USED" -> throw gone(r);
            case "NOSCAN" -> throw new ResponseStatusException(CONFLICT, "请先扫码");
            case "TAKEN" -> throw new ResponseStatusException(CONFLICT, "二维码已被其他账号扫描");
            case "STATE" -> throw new ResponseStatusException(CONFLICT, "二维码状态已变化，请刷新");
            default -> ApiResponse.ok(new Status(r, null, null), requestId);
        };
    }
}
