package com.starhub.marketing;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis side of a campaign. Every key of one campaign carries the {campaignId} hash tag so the Lua
 * scripts touch a single slot:
 * <pre>
 * starhub:mkt:{id}:meta      hash   id campus start end(ms UTC) total expire warmed paused
 * starhub:mkt:{id}:stock     string remaining reservations (display and admission only)
 * starhub:mkt:{id}:users     hash   userId -> requestId (one reservation per user)
 * starhub:mkt:{id}:reqs      hash   requestId -> STATE|userId|acceptedAtMs
 * starhub:mkt:{id}:idem      hash   userId:Idempotency-Key -> requestId
 * starhub:mkt:{id}:stream    stream accepted events, consumer group "relay"
 * starhub:mkt:{id}:returned  hash   requestId -> time a failed reservation was returned
 *                                    (or released:time when closed without returning, V0.8)
 * starhub:mkt:{id}:released  string places closed without returning since the last rebuild (V0.8)
 * starhub:mkt:idem:{u&lt;userId&gt;}:&lt;sha&gt;  string campaignId (key scope across campaigns, 8 days)
 * starhub:mkt:workers                hash   consumer -> BUSY|ms or IDLE|ms (V0.8, unacked tracking)
 * </pre>
 * Invariant of the Lua scripts: stock + HLEN(users) + released == total. meta.epoch is the recovery
 * generation; every stream entry carries the epoch it was admitted under.
 * All campaign keys expire 7 days after the campaign ends. MySQL stays the source of truth.
 */
@Component
public class Reservations {
    static final String GROUP = "relay";
    static final Duration KEY_SCOPE = Duration.ofDays(8);
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<List> claim = script("claim", List.class);
    private final DefaultRedisScript<String> warmup = script("warmup", String.class);
    private final DefaultRedisScript<String> compensate = script("compensate", String.class);
    private final DefaultRedisScript<String> rebuild = script("rebuild", String.class);
    private final DefaultRedisScript<String> release = script("release", String.class);
    static final String WORKERS = "starhub:mkt:workers";

    Reservations(StringRedisTemplate redis) {
        this.redis = redis;
    }

    private static <T> DefaultRedisScript<T> script(String name, Class<T> type) {
        var script = new DefaultRedisScript<T>();
        script.setLocation(new ClassPathResource("lua/" + name + ".lua"));
        script.setResultType(type);
        return script;
    }

    static String key(long campaign, String part) {
        return "starhub:mkt:{" + campaign + "}:" + part;
    }

    static String stream(long campaign) {
        return key(campaign, "stream");
    }

    /** Request ids embed the campaign so a status lookup knows the hash slot. */
    static String newRequestId(long campaign) {
        return campaign + "." + UUID.randomUUID().toString().replace("-", "");
    }

    static final java.util.regex.Pattern REQUEST = java.util.regex.Pattern.compile("[1-9][0-9]{0,18}\\.[0-9a-f]{32}");

    static long campaignOf(String requestId) {
        if (requestId == null || !REQUEST.matcher(requestId).matches()) throw new IllegalArgumentException("requestId");
        return Long.parseLong(requestId.substring(0, requestId.indexOf('.')));
    }

    public enum Outcome { ACCEPTED, EXISTING, DUPLICATE, NOT_STARTED, ENDED, SOLD_OUT, FORBIDDEN, UNAVAILABLE, INVALID }

    /** {@code state} is the raw reqs value (STATE|user|ms) for EXISTING/DUPLICATE, or a detail code. */
    public record Admission(Outcome outcome, String requestId, String detail) {}

    Admission claim(long campaign, long user, long campus, String idempotencyKey, String requestId, String trace) {
        List<?> reply = redis.execute(claim,
                List.of(key(campaign, "meta"), key(campaign, "stock"), key(campaign, "users"),
                        key(campaign, "reqs"), key(campaign, "idem"), stream(campaign)),
                Long.toString(user), Long.toString(campus), idempotencyKey, requestId, trace, Long.toString(campaign));
        return admission(reply);
    }

    static Admission admission(List<?> reply) {
        if (reply == null || reply.isEmpty()) return new Admission(Outcome.UNAVAILABLE, null, "NO_REPLY");
        Outcome outcome = Outcome.valueOf(String.valueOf(reply.get(0)));
        String second = reply.size() > 1 ? String.valueOf(reply.get(1)) : "";
        String third = reply.size() > 2 ? String.valueOf(reply.get(2)) : "";
        return switch (outcome) {
            case ACCEPTED, EXISTING, DUPLICATE -> new Admission(outcome, second, third);
            default -> new Admission(outcome, null, second);
        };
    }

    /** Parsed reqs value. */
    record Pending(String state, long userId, long acceptedAt) {
        static Pending parse(String raw) {
            if (raw == null || raw.isEmpty()) return null;
            String[] parts = raw.split("\\|");
            if (parts.length != 3) return null;
            try {
                return new Pending(parts[0], Long.parseLong(parts[1]), Long.parseLong(parts[2]));
            } catch (NumberFormatException invalid) {
                return null;
            }
        }
    }

    Pending pending(String requestId) {
        long campaign = campaignOf(requestId);
        Object raw = redis.opsForHash().get(key(campaign, "reqs"), requestId);
        return raw == null ? null : Pending.parse(raw.toString());
    }

    String holder(long campaign, long user) {
        Object raw = redis.opsForHash().get(key(campaign, "users"), Long.toString(user));
        return raw == null ? null : raw.toString();
    }

    /** Remaining reservations, or null when the counter is missing or not a number. */
    Long stock(long campaign) {
        String raw = redis.opsForValue().get(key(campaign, "stock"));
        try {
            return raw == null ? null : Long.valueOf(raw);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    String paused(long campaign) {
        Object raw = redis.opsForHash().get(key(campaign, "meta"), "paused");
        return raw == null ? null : raw.toString();
    }

    /**
     * Binds one idempotency key of a user to one campaign. Returns false when the key was already
     * used for a different campaign (same key, different parameters).
     */
    boolean bindKey(long user, String idempotencyKey, long campaign) {
        String slot = "starhub:mkt:idem:{u" + user + "}:" + sha256(idempotencyKey);
        Boolean fresh = redis.opsForValue().setIfAbsent(slot, Long.toString(campaign), KEY_SCOPE);
        if (Boolean.TRUE.equals(fresh)) return true;
        String bound = redis.opsForValue().get(slot);
        return bound == null || bound.equals(Long.toString(campaign));
    }

    String warmup(Campaigns.Campaign c, long expireAt, boolean first) {
        return redis.execute(warmup, List.of(key(c.id(), "meta"), key(c.id(), "stock"), stream(c.id())),
                Long.toString(c.id()), Long.toString(c.campusId()), Long.toString(c.startAt().toEpochMilli()),
                Long.toString(c.endAt().toEpochMilli()), Long.toString(c.total()), Long.toString(expireAt),
                Long.toString(c.remaining()), first ? "1" : "0", Integer.toString(Math.max(1, c.epoch())));
    }

    String compensate(long campaign, long user, String requestId) {
        return redis.execute(compensate, List.of(key(campaign, "users"), key(campaign, "stock"),
                key(campaign, "reqs"), key(campaign, "returned")),
                Long.toString(user), requestId, Long.toString(System.currentTimeMillis()));
    }

    /**
     * Rebuilds the campaign keys from MySQL under a new epoch. {@code lost} are request ids that only
     * Redis knew and that are no longer in flight; they are marked LOST (claim again), never recreated.
     */
    String rebuild(Campaigns.Campaign c, long expireAt, long stock, int epoch, Map<Long, String> holders,
                   Collection<String> lost) {
        List<String> args = new ArrayList<>(List.of(Long.toString(c.id()), Long.toString(c.campusId()),
                Long.toString(c.startAt().toEpochMilli()), Long.toString(c.endAt().toEpochMilli()),
                Long.toString(c.total()), Long.toString(expireAt), Long.toString(stock), Integer.toString(epoch),
                Integer.toString(holders.size())));
        holders.forEach((user, request) -> {
            args.add(Long.toString(user));
            args.add(request);
        });
        args.addAll(lost);
        return redis.execute(rebuild, List.of(key(c.id(), "meta"), key(c.id(), "stock"), key(c.id(), "users"),
                stream(c.id()), key(c.id(), "reqs"), key(c.id(), "released")), args.toArray());
    }

    /** Frees a user's mapping without returning the place (administrator CLOSE). Once per request. */
    String release(long campaign, long user, String requestId) {
        return redis.execute(release, List.of(key(campaign, "users"), key(campaign, "reqs"),
                key(campaign, "returned"), key(campaign, "released")),
                Long.toString(user), requestId, Long.toString(System.currentTimeMillis()));
    }

    /** Recovery epoch in the metadata hash; 1 for V0.7 keys without the field, null without metadata. */
    Integer epoch(long campaign) {
        String meta = key(campaign, "meta");
        if (!"hash".equals(type(meta))) return null;
        Object raw = redis.opsForHash().get(meta, "epoch");
        try {
            return raw == null ? 1 : Integer.valueOf(raw.toString());
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }

    long released(long campaign) {
        String raw = redis.opsForValue().get(key(campaign, "released"));
        try {
            return raw == null ? 0 : Long.parseLong(raw);
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }

    /** userId -> requestId of every place currently held in Redis. */
    Map<Long, String> holders(long campaign) {
        Map<Long, String> result = new HashMap<>();
        redis.opsForHash().entries(key(campaign, "users")).forEach((user, request) -> {
            try {
                result.put(Long.parseLong(user.toString()), request.toString());
            } catch (NumberFormatException ignored) {
                // a corrupt field is reported by the reconciliation as an unexplained difference
            }
        });
        return result;
    }

    /** requestId -> parsed state of every request Redis admitted for the campaign. */
    Map<String, Pending> requests(long campaign) {
        Map<String, Pending> result = new HashMap<>();
        redis.opsForHash().entries(key(campaign, "reqs")).forEach((request, raw) -> {
            Pending p = Pending.parse(raw.toString());
            if (p != null) result.put(request.toString(), p);
        });
        return result;
    }

    /** Relay view of one stream: undelivered (after last-delivered-id) and pending (read, not XACKed). */
    record StreamState(boolean exists, boolean group, long length, long pending, long undelivered,
                       Set<String> inFlightRequests) {}

    StreamState streamState(long campaign, int limit) {
        String key = stream(campaign);
        if (!"stream".equals(type(key))) return new StreamState(false, false, 0, 0, 0, Set.of());
        long length = Optional.ofNullable(redis.opsForStream().size(key)).orElse(0L);
        String lastDelivered = null;
        long pending = 0;
        for (var g : redis.opsForStream().groups(key)) {
            if (GROUP.equals(g.groupName())) {
                lastDelivered = g.lastDeliveredId();
                pending = g.pendingCount();
            }
        }
        if (lastDelivered == null) {
            Set<String> all = new HashSet<>();
            for (var r : redis.opsForStream().range(key, Range.unbounded(),
                    org.springframework.data.redis.connection.Limit.limit().count(limit)))
                all.add(String.valueOf(r.getValue().get("requestId")));
            return new StreamState(true, false, length, 0, length, all);
        }
        Set<String> inFlight = new HashSet<>();
        var after = redis.opsForStream().range(key, Range.of(Range.Bound.exclusive(lastDelivered), Range.Bound.unbounded()),
                org.springframework.data.redis.connection.Limit.limit().count(limit));
        for (var r : after) inFlight.add(String.valueOf(r.getValue().get("requestId")));
        if (pending > 0) {
            var details = redis.opsForStream().pending(key, GROUP, Range.unbounded(), Math.min(limit, pending));
            for (var p : details) {
                String id = p.getIdAsString();
                for (var r : redis.opsForStream().range(key, Range.closed(id, id)))
                    inFlight.add(String.valueOf(r.getValue().get("requestId")));
            }
        }
        return new StreamState(true, true, length, pending, after.size(), inFlight);
    }

    /** Consumer liveness markers written by every ClaimWorker around each poll (V0.8). */
    void markWorker(String consumer, boolean busy) {
        redis.opsForHash().put(WORKERS, consumer, (busy ? "BUSY|" : "IDLE|") + System.currentTimeMillis());
    }

    void forgetWorker(String consumer) {
        redis.opsForHash().delete(WORKERS, consumer);
    }

    /** consumer -> raw marker. */
    Map<String, String> workers() {
        Map<String, String> result = new TreeMap<>();
        redis.opsForHash().entries(WORKERS).forEach((k, v) -> result.put(k.toString(), v.toString()));
        return result;
    }

    /** Sets or clears ("0") the admission pause flag. Only when the metadata hash exists. */
    boolean pause(long campaign, String reason) {
        String meta = key(campaign, "meta");
        if (!"hash".equals(type(meta))) return false;
        redis.opsForHash().put(meta, "paused", reason);
        return true;
    }

    String type(String key) {
        var type = redis.type(key);
        return type == null ? "none" : type.code();
    }

    Map<String, Object> inspect(long campaign) {
        Map<String, Object> view = new LinkedHashMap<>();
        for (String part : List.of("meta", "stock", "users", "reqs", "idem", "stream", "returned", "released")) {
            view.put(part + "Type", type(key(campaign, part)));
        }
        view.put("stock", redis.opsForValue().get(key(campaign, "stock")));
        view.put("paused", paused(campaign));
        view.put("holders", redis.opsForHash().size(key(campaign, "users")));
        view.put("returned", redis.opsForHash().size(key(campaign, "returned")));
        view.put("released", redis.opsForValue().get(key(campaign, "released")));
        view.put("epoch", "hash".equals(type(key(campaign, "meta"))) ? redis.opsForHash().get(key(campaign, "meta"), "epoch") : null);
        String stream = stream(campaign);
        if ("stream".equals(type(stream))) {
            view.put("streamLength", redis.opsForStream().size(stream));
            try {
                var summary = redis.opsForStream().pending(stream, GROUP);
                view.put("streamPending", summary == null ? 0 : summary.getTotalPendingMessages());
            } catch (RuntimeException noGroup) {
                view.put("streamPending", "NO_GROUP");
            }
            try {
                var groups = redis.opsForStream().groups(stream);
                groups.forEach(g -> {
                    if (GROUP.equals(g.groupName())) view.put("streamLastDelivered", g.lastDeliveredId());
                });
            } catch (RuntimeException ignored) {
                // reported through streamPending
            }
        }
        return view;
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8))).substring(0, 32);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
