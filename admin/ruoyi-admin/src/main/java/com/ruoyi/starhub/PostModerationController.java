package com.ruoyi.starhub;

import com.ruoyi.common.utils.SecurityUtils;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** V0.12: community moderation queue. Core keeps hide/restore and the audit trail; this only checks RuoYi permissions. */
@RestController
@RequestMapping("/starhub/posts")
public class PostModerationController {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String key;

    public PostModerationController(@Value("${STARHUB_INTERNAL_KEY}") String key) {
        this.key = key;
    }

    @GetMapping
    @PreAuthorize("@ss.hasPermi('starhub:post:list')")
    public ResponseEntity<byte[]> list(@RequestParam(defaultValue="hidden") String filter) {
        if (!filter.matches("hidden|reported")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return call("posts?filter=" + filter, null);
    }

    @PostMapping(value="/{id}/moderate", consumes=MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("@ss.hasPermi('starhub:post:moderate')")
    public ResponseEntity<byte[]> moderate(@PathVariable long id, @RequestBody byte[] body) {
        return call("posts/" + id + "/moderate", body);
    }

    private ResponseEntity<byte[]> call(String path, byte[] body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:8100/internal/admin/" + path))
                .timeout(Duration.ofSeconds(8))
                .header("X-Internal-Key", key)
                .header("X-Operator-Id", SecurityUtils.getUserId().toString());
        if (body != null) request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        try {
            var result = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            return ResponseEntity.status(result.statusCode()).cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON).body(result.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        } catch (IOException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
}
