package com.ruoyi.starhub;

import com.ruoyi.common.utils.SecurityUtils;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/starhub/listings")
public class ListingReviewController {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String key;

    public ListingReviewController(@Value("${STARHUB_INTERNAL_KEY}") String key) {
        this.key = key;
    }

    @GetMapping
    @PreAuthorize("@ss.hasPermi('starhub:listing:list')")
    public ResponseEntity<byte[]> list(@RequestParam(defaultValue="PENDING") String status) {
        if (!status.matches("PENDING|REJECTED|ON_SALE")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return call("listings?status=" + status, null);
    }

    @GetMapping("/media/{id:[0-9a-f]{32}}")
    @PreAuthorize("@ss.hasPermi('starhub:listing:list')")
    public ResponseEntity<byte[]> image(@PathVariable String id) {
        return call("media/" + id, null);
    }

    @PostMapping(value="/{id}/review", consumes=MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("@ss.hasPermi('starhub:listing:review')")
    public ResponseEntity<byte[]> review(@PathVariable long id, @RequestBody byte[] body) {
        return call("listings/" + id + "/review", body);
    }

    private ResponseEntity<byte[]> call(String path, byte[] body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:8100/internal/admin/" + path))
                .timeout(Duration.ofSeconds(8))
                .header("X-Internal-Key",key)
                .header("X-Operator-Id",SecurityUtils.getUserId().toString());
        if (body != null) request.header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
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
