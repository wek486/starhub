package com.starhub.core;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.function.LongSupplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * Opaque, HMAC-signed paging cursor. It binds the campus, a digest of the normalised criteria,
 * the effective sort and an expiry, so it cannot be replayed across campuses or queries.
 * Any Core instance holding the shared internal key can continue it, and any search instance
 * can serve the embedded point in time.
 */
final class SearchCursor {
    static final String ELASTIC = "es";
    static final String DATABASE = "db";
    static final long ELASTIC_SECONDS = 300;
    static final long DATABASE_SECONDS = 600;
    private static final int MAX_LENGTH = 8192;

    /** after is a JSON array: Elasticsearch sort values, or [publishedAtMillis,id] for MySQL. */
    record State(String kind, long campus, String digest, String sort, long expires, String pit, String after) {}

    private final byte[] key;
    private final ObjectMapper json;
    private final LongSupplier clock;

    SearchCursor(String secret, ObjectMapper json, LongSupplier clock) {
        this.key = hmac(secret.getBytes(StandardCharsets.UTF_8), "starhub-search-cursor-v1".getBytes(StandardCharsets.UTF_8));
        this.json = json;
        this.clock = clock;
    }

    long now() {
        return clock.getAsLong() / 1000;
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    String encode(State state) {
        byte[] payload = json.writeValueAsBytes(state);
        var b64 = Base64.getUrlEncoder().withoutPadding();
        return b64.encodeToString(payload) + "." + b64.encodeToString(hmac(key, payload));
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "翻页参数无效，请重新搜索");
    }

    /**
     * Verifies signature first, then binding. digest may be null when only the campus matters
     * (releasing a cursor). Expired cursors return 410 so the page can prompt a new search.
     */
    State decode(String token, long campus, String digest) {
        if (token == null || token.length() > MAX_LENGTH) throw invalid();
        int dot = token.indexOf('.');
        if (dot <= 0 || dot != token.lastIndexOf('.')) throw invalid();
        byte[] payload, signature;
        try {
            var b64 = Base64.getUrlDecoder();
            payload = b64.decode(token.substring(0, dot));
            signature = b64.decode(token.substring(dot + 1));
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
        if (!MessageDigest.isEqual(hmac(key, payload), signature)) throw invalid();
        State state;
        try {
            state = json.readValue(payload, State.class);
        } catch (RuntimeException malformed) {
            throw invalid();
        }
        if (state == null || state.campus() != campus || !(ELASTIC.equals(state.kind()) || DATABASE.equals(state.kind())))
            throw invalid();
        if (digest != null && !digest.equals(state.digest()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "搜索条件已变化，请重新搜索");
        if (state.expires() < now()) throw new ResponseStatusException(HttpStatus.GONE, "搜索结果已过期，请重新搜索");
        return state;
    }
}
