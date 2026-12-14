package com.starhub.core;

import java.util.Map;
import org.springframework.web.bind.annotation.*;

/** Loopback-only counters for benchmarks. Requires X-Internal-Key; the gateway never routes /internal. */
@RestController
@RequestMapping("/internal/metrics")
class InternalMetrics {
    private final ListingCache cache;
    private final SqlCounter sql;

    InternalMetrics(ListingCache cache, SqlCounter sql) {
        this.cache = cache;
        this.sql = sql;
    }

    @GetMapping
    Map<String, Object> read() {
        return Map.of("cache", cache.stats(), "sql", sql.snapshot());
    }

    @PostMapping("/reset")
    Map<String, Object> reset() {
        cache.reset();
        sql.reset();
        return read();
    }
}
