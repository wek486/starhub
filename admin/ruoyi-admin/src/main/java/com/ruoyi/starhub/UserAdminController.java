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
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * V0.24 student user management. Core owns accounts, the audit trail and the student's notices;
 * RuoYi only checks permissions (starhub:user:list to look, starhub:user:manage to act) and passes
 * the operator id along.
 */
@RestController
@RequestMapping("/starhub/users")
public class UserAdminController {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String key;
    private final String core;

    public UserAdminController(@Value("${STARHUB_INTERNAL_KEY}") String key,
                               @Value("${STARHUB_CORE_URL:http://127.0.0.1:8100}") String core) {
        this.key = key;
        this.core = core;
    }

    @GetMapping
    @PreAuthorize("@ss.hasPermi('starhub:user:list')")
    public ResponseEntity<byte[]> list(@RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "") String state,
                                       @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        if (!state.matches("|ACTIVE|DISABLED|DELETED|DELETING") || q.length() > 64 || page < 1 || size < 1 || size > 100)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return call("users?q=" + URLEncoder.encode(q, StandardCharsets.UTF_8) + "&state=" + state + "&page=" + page + "&size=" + size, null);
    }

    @GetMapping("/{id}")
    @PreAuthorize("@ss.hasPermi('starhub:user:list')")
    public ResponseEntity<byte[]> detail(@PathVariable long id) {
        return call("users/" + id, null);
    }

    @PostMapping(value = "/{id}/{action}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("@ss.hasPermi('starhub:user:manage')")
    public ResponseEntity<byte[]> act(@PathVariable long id, @PathVariable String action, @RequestBody byte[] body) {
        if (!action.matches("disable|enable|sign-out|reset-profile|unbind-wechat")) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return call("users/" + id + "/" + action, body);
    }

    private ResponseEntity<byte[]> call(String path, byte[] body) {
        var request = HttpRequest.newBuilder(URI.create(core + "/internal/admin/" + path))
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
