package com.ruoyi.starhub;

import com.ruoyi.common.utils.SecurityUtils;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * V0.8: one forwarder to the marketing service's internal API for every StarHub admin controller.
 * RuoYi checks the menu permission and writes its operation log; the marketing service validates and
 * executes the command and writes its own ops log with the operator id. The browser never sees the
 * internal key.
 */
@Component
public class MarketingProxy {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String key;
    private final String base;

    public MarketingProxy(@Value("${STARHUB_INTERNAL_KEY}") String key,
                          @Value("${STARHUB_MARKETING_URL:http://127.0.0.1:8130}") String base) {
        this.key = key;
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    static String query(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    public ResponseEntity<byte[]> call(String method, String path, String body) {
        return call(method, path, body, 8);
    }

    /** Reconcile and rebuild read whole campaigns; they get a longer timeout. */
    public ResponseEntity<byte[]> call(String method, String path, String body, int timeoutSeconds) {
        var request = HttpRequest.newBuilder(URI.create(base + "/internal/marketing/" + path))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("X-Internal-Key", key)
                .header("X-Operator-Id", SecurityUtils.getUserId().toString());
        if (body == null) request.method(method, HttpRequest.BodyPublishers.noBody());
        else request.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        try {
            var result = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            var type = result.headers().firstValue("Content-Type").orElse("application/json");
            return ResponseEntity.status(result.statusCode()).cacheControl(CacheControl.noStore())
                    .contentType(MediaType.parseMediaType(type)).body(result.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (IOException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
}
