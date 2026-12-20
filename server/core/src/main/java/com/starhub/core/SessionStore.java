package com.starhub.core;

import java.time.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.*;
import com.nimbusds.jwt.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

@Service
public class SessionStore {
    static final Duration LIFETIME = Duration.ofDays(7);
    static final int ACCESS_SECONDS = 900;
    private static final String PREFIX = "starhub:v2:";
    private final StringRedisTemplate redis;
    private final byte[] key;
    private final SecureRandom random = new SecureRandom();

    SessionStore(StringRedisTemplate redis, @Value("${STARHUB_JWT_KEY}") String secret) {
        this.redis = redis;
        key = secret.getBytes(StandardCharsets.UTF_8);
        if (key.length < 32) throw new IllegalStateException("STARHUB_JWT_KEY too short");
    }

    record Tokens(StudentSession session, String access, String refresh) {}
    /** V0.24: method (PASSWORD / WECHAT / QR) and a masked network prefix; empty for sessions opened before V0.24. */
    record Device(String sid, String name, long loginTime, boolean current, String method, String network) {}

    private String index(long user) {return PREFIX+"user:"+user;}
    private String session(String sid) {return PREFIX+"sid:"+sid;}

    private String secret() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {throw new IllegalStateException(ex);}
    }

    void throttle(String username) {
        Long attempts = redis.execute(new DefaultRedisScript<>("""
                local n = redis.call('INCR',KEYS[1])
                if n == 1 then redis.call('EXPIRE',KEYS[1],60) end
                return n
                """,Long.class),List.of(PREFIX+"login:"+hash(username.toLowerCase(Locale.ROOT))));
        if (attempts != null && attempts > 60) throw new ResponseStatusException(TOO_MANY_REQUESTS,"请稍后再试");
    }

    Tokens open(long user, String device) { return open(user, device, "", ""); }

    Tokens open(long user, String device, String method, String network) {
        String sid = UUID.randomUUID().toString();
        String refresh = sid+"."+secret();
        long now = System.currentTimeMillis();
        redis.execute(new DefaultRedisScript<>("""
                redis.call('HSET',KEYS[1],'uid',ARGV[1],'digest',ARGV[2],'device',ARGV[3],'time',ARGV[4],'method',ARGV[8],'net',ARGV[9])
                redis.call('EXPIRE',KEYS[1],ARGV[5])
                redis.call('ZREMRANGEBYSCORE',KEYS[2],'-inf',ARGV[7])
                redis.call('ZADD',KEYS[2],ARGV[4],ARGV[6])
                redis.call('EXPIRE',KEYS[2],ARGV[5])
                return 1
                """,Long.class),List.of(session(sid),index(user)),Long.toString(user),hash(refresh),
                device,Long.toString(now),Long.toString(LIFETIME.toSeconds()),sid,Long.toString(now-LIFETIME.toMillis()),
                method==null?"":method,network==null?"":network);
        return issue(new StudentSession(user,sid),refresh);
    }

    // Keep the original absolute expiry. Only a previously consumed secret can revoke for replay.
    private static final DefaultRedisScript<String> ROTATE = new DefaultRedisScript<>("""
            local current=redis.call('HGET',KEYS[1],'digest')
            if not current then return nil end
            if current~=ARGV[1] then
              if redis.call('EXISTS',KEYS[2])==1 then redis.call('DEL',KEYS[1]) end
              return nil
            end
            local ttl=redis.call('PTTL',KEYS[1])
            if ttl<=0 then return nil end
            redis.call('SET',KEYS[2],'1','PX',ttl)
            redis.call('HSET',KEYS[1],'digest',ARGV[2])
            return redis.call('HGET',KEYS[1],'uid')
            """,String.class);

    Tokens rotate(String old) {
        if (old == null || !old.matches("[0-9a-f-]{36}\\.[0-9a-f]{64}")) throw unauthorized();
        String sid = old.substring(0,36);
        String refresh = sid+"."+secret();
        String user = redis.execute(ROTATE,List.of(session(sid),PREFIX+"used:"+hash(old)),hash(old),hash(refresh));
        if (user == null) throw unauthorized();
        return issue(new StudentSession(Long.parseLong(user),sid),refresh);
    }

    static ResponseStatusException unauthorized() {return new ResponseStatusException(UNAUTHORIZED,"请重新登录");}

    private Tokens issue(StudentSession identity, String refresh) {
        Instant now = Instant.now();
        var claims = new JWTClaimsSet.Builder().subject(Long.toString(identity.userId()))
                .issuer("starhub-core").audience("student").claim("sid",identity.sid())
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(ACCESS_SECONDS))).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256),claims);
        try {jwt.sign(new MACSigner(key));}
        catch (JOSEException ex) {throw new IllegalStateException(ex);}
        return new Tokens(identity,jwt.serialize(),refresh);
    }

    StudentSession verify(String token) {
        try {
            SignedJWT jwt = SignedJWT.parse(token);
            if (!JWSAlgorithm.HS256.equals(jwt.getHeader().getAlgorithm()) || !jwt.verify(new MACVerifier(key))) return null;
            var c = jwt.getJWTClaimsSet();
            if (!"starhub-core".equals(c.getIssuer()) || !c.getAudience().contains("student")
                    || c.getExpirationTime()==null || !c.getExpirationTime().after(new Date())) return null;
            String sid = c.getStringClaim("sid");
            if (c.getSubject()==null || !c.getSubject().equals(redis.opsForHash().get(session(sid),"uid"))) return null;
            return new StudentSession(Long.parseLong(c.getSubject()),sid);
        } catch (java.text.ParseException | JOSEException | IllegalArgumentException ex) {return null;}
    }

    List<Device> devices(StudentSession caller) {
        List<Device> result = new ArrayList<>();
        for (String sid : redis.opsForZSet().reverseRange(index(caller.userId()),0,-1)) {
            Map<Object,Object> values = redis.opsForHash().entries(session(sid));
            if (Long.toString(caller.userId()).equals(values.get("uid"))) {
                result.add(new Device(sid,(String)values.get("device"),Long.parseLong((String)values.get("time")),sid.equals(caller.sid()),
                        (String)values.getOrDefault("method",""),(String)values.getOrDefault("net","")));
            }
        }
        return result;
    }

    void revoke(StudentSession caller, String sid) {
        String owner = Long.toString(caller.userId());
        if (!owner.equals(redis.opsForHash().get(session(sid),"uid")))
            throw new ResponseStatusException(NOT_FOUND,"设备不存在");
        redis.delete(session(sid));
        redis.opsForZSet().remove(index(caller.userId()),sid);
    }

    /** V0.24: signs the account out everywhere except keep (null = everywhere). Returns how many sessions ended. */
    int revokeAll(long user, String keep) {
        int ended = 0;
        var sids = redis.opsForZSet().range(index(user),0,-1);
        if (sids == null) return 0;
        for (String sid : sids) {
            if (sid.equals(keep)) continue;
            if (Long.toString(user).equals(redis.opsForHash().get(session(sid),"uid"))) ended++;
            redis.delete(session(sid));
            redis.opsForZSet().remove(index(user),sid);
        }
        return ended;
    }
}
