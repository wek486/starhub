package com.starhub.gateway.ratelimit;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;

/**
 * Rule matching, caller identity and the token buckets. Shared state lives in Redis
 * ({@code starhub:rl:{gw}:<rule>:<key>}, one hash per bucket with tokens and timestamp, clock = Redis
 * TIME so every gateway instance agrees). All buckets of one request are checked and taken in one
 * Lua call: either every bucket gives a token or none is consumed.
 * <p>
 * Identity: the gateway does not hold the token signing key. It reads {@code sid} and {@code sub}
 * from the token payload without trusting them and accepts the user only when Core's session hash
 * {@code starhub:v2:sid:<sid>} names the same user. A forged token therefore cannot spend another
 * user's bucket without knowing that user's random session id; anything unverifiable is limited by
 * IP. The services still verify the token themselves.
 */
public class RateLimiter {
    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);
    static final String PREFIX = "starhub:rl:{gw}:";
    private static final Pattern SID = Pattern.compile("\"sid\"\\s*:\\s*\"([A-Za-z0-9-]{8,64})\"");
    private static final Pattern SUB = Pattern.compile("\"sub\"\\s*:\\s*\"([1-9][0-9]{0,18})\"");
    /** IPv4 dotted quad or an IPv6 literal (must contain ':'): never a host name, so no DNS lookup. */
    private static final Pattern IP = Pattern.compile("(?:\\d{1,3}(?:\\.\\d{1,3}){3})|(?=.{2,45}$)[0-9A-Fa-f.]*:[0-9A-Fa-f:.]*");
    static final RedisScript<List> BUCKETS = RedisScript.of("""
        if redis.replicate_commands then pcall(redis.replicate_commands) end
        local t = redis.call('TIME')
        local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
        local tokens = {}
        local wait, blocked = 0, 0
        for i = 1, #KEYS do
          local cap, rate = tonumber(ARGV[2 * i - 1]), tonumber(ARGV[2 * i])
          local v = redis.call('HMGET', KEYS[i], 'tk', 'ts')
          local tk, ts = tonumber(v[1]), tonumber(v[2])
          if tk == nil or ts == nil then tk, ts = cap, now end
          if now > ts then tk = math.min(cap, tk + (now - ts) * rate / 1000) end
          tokens[i] = tk
          if tk < 1 then
            local w = math.ceil((1 - tk) * 1000 / rate)
            if w > wait then wait, blocked = w, i end
          end
        end
        if blocked > 0 then return {0, wait, blocked} end
        for i = 1, #KEYS do
          local cap, rate = tonumber(ARGV[2 * i - 1]), tonumber(ARGV[2 * i])
          redis.call('HSET', KEYS[i], 'tk', tostring(tokens[i] - 1), 'ts', tostring(now))
          redis.call('PEXPIRE', KEYS[i], math.ceil(cap * 1000 / rate) + 1000)
        end
        return {1, 0, 0}
        """, List.class);

    /** A compiled rule. */
    record Compiled(RateLimitProperties.Rule rule, PathPattern pattern) {}

    /** One bucket a request must take a token from. */
    record Bucket(String ruleId, String key, double capacity, double rate) {
        String redisKey() {
            return PREFIX + ruleId + ":" + key;
        }
    }

    /** allowed, or the rule that refused and how long to wait. degraded: decided without Redis. */
    record Decision(boolean allowed, String ruleId, long retryAfterMs, boolean degraded, boolean unavailable) {
        static final Decision ALLOW = new Decision(true, null, 0, false, false);
    }

    private final RateLimitProperties props;
    private final List<Compiled> rules;
    private final Set<String> trusted;
    private final ReactiveStringRedisTemplate redis;
    private final Map<String, double[]> local = new ConcurrentHashMap<>();
    private final Map<String, long[]> sessions = new ConcurrentHashMap<>();
    private final Map<String, String> sessionUsers = new ConcurrentHashMap<>();

    public RateLimiter(RateLimitProperties props, ReactiveStringRedisTemplate redis) {
        this.props = props;
        this.redis = redis;
        List<Compiled> compiled = new ArrayList<>();
        for (var rule : props.rules()) {
            if (rule.id() == null || !rule.id().matches("[a-z0-9-]{1,40}") || rule.path() == null
                    || rule.capacity() < 1 || rule.ratePerSecond() <= 0
                    || !Set.of("user", "ip", "campaign", "global").contains(rule.key()))
                throw new IllegalArgumentException("Invalid rate limit rule " + rule);
            compiled.add(new Compiled(rule, PathPatternParser.defaultInstance.parse(rule.path())));
        }
        this.rules = List.copyOf(compiled);
        Set<String> t = new HashSet<>();
        for (String ip : props.trustedProxies()) t.add(normalize(ip.strip()));
        this.trusted = Set.copyOf(t);
    }

    boolean enabled() {
        return props.enabled() && !rules.isEmpty();
    }

    static String normalize(String ip) {
        if (ip == null || ip.isEmpty()) return "";
        String value = ip.startsWith("[") && ip.endsWith("]") ? ip.substring(1, ip.length() - 1) : ip;
        if (!IP.matcher(value).matches()) return value;
        try {
            // Literal only (the pattern above excludes host names): no DNS lookup happens here.
            return InetAddress.getByName(value).getHostAddress();
        } catch (java.net.UnknownHostException invalid) {
            return value;
        }
    }

    /**
     * The client address. X-Forwarded-For is only read when the direct peer is a trusted proxy; then
     * the right-most entry that is not itself a trusted proxy is the client (entries to its left were
     * written by the client and can be anything).
     */
    String clientIp(InetSocketAddress remote, List<String> forwarded) {
        String peer = remote == null || remote.getAddress() == null ? "unknown" : normalize(remote.getAddress().getHostAddress());
        if (!trusted.contains(peer) || forwarded == null || forwarded.isEmpty()) return peer;
        List<String> hops = new ArrayList<>();
        for (String header : forwarded) for (String part : header.split(",")) if (!part.isBlank()) hops.add(part.strip());
        for (int i = hops.size() - 1; i >= 0; i--) {
            String hop = normalize(hops.get(i));
            if (trusted.contains(hop)) continue;
            return IP.matcher(hop).matches() ? hop : peer;
        }
        return peer;
    }

    /** sid and sub from the unverified token payload, or null. */
    static String[] claims(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) return null;
        String[] parts = authorization.substring(7).split("\\.");
        if (parts.length != 3 || parts[1].length() > 4096) return null;
        String payload;
        try {
            payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        Matcher sid = SID.matcher(payload), sub = SUB.matcher(payload);
        return sid.find() && sub.find() ? new String[]{sid.group(1), sub.group(1)} : null;
    }

    /** The verified user id behind a token, or empty when Core has no such session. */
    Mono<Optional<String>> user(String authorization) {
        String[] c = claims(authorization);
        if (c == null) return Mono.just(Optional.empty());
        String sid = c[0], sub = c[1];
        long now = System.currentTimeMillis();
        long[] cached = sessions.get(sid);
        if (cached != null && now - cached[0] < props.sessionCacheMs()) {
            String owner = sessionUsers.get(sid);
            return Mono.just(sub.equals(owner) ? Optional.of(sub) : Optional.empty());
        }
        return redis.opsForHash().get("starhub:v2:sid:" + sid, "uid").map(Object::toString)
                .defaultIfEmpty("")
                .timeout(Duration.ofMillis(props.redisTimeoutMs()))
                .map(owner -> {
                    if (sessions.size() > 50_000) {
                        sessions.clear();
                        sessionUsers.clear();
                    }
                    sessions.put(sid, new long[]{now});
                    sessionUsers.put(sid, owner);
                    return sub.equals(owner) ? Optional.of(sub) : Optional.<String>empty();
                })
                .onErrorResume(unavailable -> Mono.just(Optional.empty()));
    }

    /** Rules that apply to the request, with their key values. */
    Mono<List<Bucket>> buckets(String method, String path, InetSocketAddress remote, List<String> forwarded,
                               String authorization) {
        List<Compiled> matched = new ArrayList<>();
        List<Map<String, String>> variables = new ArrayList<>();
        PathContainer container = PathContainer.parsePath(path);
        for (Compiled c : rules) {
            if (!"*".equals(c.rule().method()) && !c.rule().method().equalsIgnoreCase(method)) continue;
            var info = c.pattern().matchAndExtract(container);
            if (info == null) continue;
            matched.add(c);
            variables.add(info.getUriVariables());
        }
        if (matched.isEmpty()) return Mono.just(List.of());
        String ip = clientIp(remote, forwarded);
        boolean needsUser = matched.stream().anyMatch(c -> "user".equals(c.rule().key()));
        Mono<Optional<String>> user = needsUser ? user(authorization) : Mono.just(Optional.empty());
        return user.map(u -> {
            List<Bucket> out = new ArrayList<>();
            for (int i = 0; i < matched.size(); i++) {
                var rule = matched.get(i).rule();
                String key = switch (rule.key()) {
                    case "user" -> u.map(id -> "u:" + id).orElse("ip:" + ip);
                    case "ip" -> "ip:" + ip;
                    case "campaign" -> "c:" + variables.get(i).getOrDefault("campaign", "none");
                    default -> "all";
                };
                out.add(new Bucket(rule.id(), key, rule.capacity(), rule.ratePerSecond()));
            }
            return out;
        });
    }

    Mono<Decision> decide(List<Bucket> buckets) {
        if (buckets.isEmpty()) return Mono.just(Decision.ALLOW);
        List<String> keys = buckets.stream().map(Bucket::redisKey).toList();
        List<String> args = new ArrayList<>();
        for (Bucket b : buckets) {
            args.add(Double.toString(b.capacity()));
            args.add(Double.toString(b.rate()));
        }
        return redis.execute(BUCKETS, keys, args).next()
                .timeout(Duration.ofMillis(props.redisTimeoutMs()))
                .map(reply -> {
                    long ok = ((Number) reply.get(0)).longValue();
                    if (ok == 1) return Decision.ALLOW;
                    int index = ((Number) reply.get(2)).intValue() - 1;
                    return new Decision(false, buckets.get(Math.max(0, index)).ruleId(),
                            ((Number) reply.get(1)).longValue(), false, false);
                })
                .onErrorResume(failure -> Mono.just(degraded(buckets, failure)));
    }

    private Decision degraded(List<Bucket> buckets, Throwable failure) {
        log.warn("Rate limiter Redis unavailable, mode {}: {}", props.failMode(), failure.toString());
        return switch (props.failMode()) {
            case "open" -> new Decision(true, null, 0, true, false);
            case "closed" -> new Decision(false, null, 1000, true, true);
            default -> local(buckets, System.currentTimeMillis());
        };
    }

    /** Per-instance buckets with the same rules, used only while Redis is unreachable. */
    synchronized Decision local(List<Bucket> buckets, long now) {
        if (local.size() > 100_000) local.clear();
        double[][] state = new double[buckets.size()][];
        long wait = 0;
        String blocked = null;
        for (int i = 0; i < buckets.size(); i++) {
            Bucket b = buckets.get(i);
            double[] s = local.computeIfAbsent(b.redisKey(), k -> new double[]{b.capacity(), now});
            double tokens = Math.min(b.capacity(), s[0] + Math.max(0, now - s[1]) * b.rate() / 1000.0);
            state[i] = new double[]{tokens, now};
            if (tokens < 1) {
                long w = (long) Math.ceil((1 - tokens) * 1000 / b.rate());
                if (w > wait) {
                    wait = w;
                    blocked = b.ruleId();
                }
            }
        }
        if (blocked != null) return new Decision(false, blocked, wait, true, false);
        for (int i = 0; i < buckets.size(); i++) {
            double[] s = local.get(buckets.get(i).redisKey());
            s[0] = state[i][0] - 1;
            s[1] = state[i][1];
        }
        return new Decision(true, null, 0, true, false);
    }
}
