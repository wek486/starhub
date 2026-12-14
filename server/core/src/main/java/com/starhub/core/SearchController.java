package com.starhub.core;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.starhub.common.ApiResponse;
import com.starhub.common.SearchContract;
import feign.FeignException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * Student search. The campus always comes from the authenticated user. Elasticsearch decides
 * membership and order inside a point in time; MySQL rechecks a whole page in one query and the
 * Elasticsearch order is kept. When search is unavailable, a bounded MySQL keyset query takes over.
 */
@RestController
@RequestMapping("/api/v1/search")
class SearchController {
    private static final Logger log = LoggerFactory.getLogger(SearchController.class);
    static final int FILL_ROUNDS = 3;
    static final int SUGGESTIONS = 8;

    private final ListingMapper listings;
    private final SearchClient search;
    private final String key;
    private final SearchCursor cursors;
    private final ObjectMapper json;

    @Autowired
    SearchController(ListingMapper listings, SearchClient search, @Value("${STARHUB_INTERNAL_KEY}") String key,
                     ObjectMapper json) {
        this(listings, search, key, new SearchCursor(key, json, System::currentTimeMillis), json);
    }

    SearchController(ListingMapper listings, SearchClient search, String key, SearchCursor cursors, ObjectMapper json) {
        this.listings = listings;
        this.search = search;
        this.key = key;
        this.cursors = cursors;
        this.json = json;
    }

    record Criteria(String q, Long categoryId, Long minPriceCent, Long maxPriceCent, String sort, int size) {
        static Criteria of(String q, Long categoryId, Long minPriceCent, Long maxPriceCent, String sort, int size) {
            q = q == null ? "" : q.strip();
            if (q.length() > SearchContract.MAX_QUERY)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "关键词最多 100 个字符");
            if (sort == null || !SearchContract.SORTS.contains(sort))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "排序方式无效");
            if (size < 1 || size > SearchContract.MAX_PAGE)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "每页数量应为 1～50");
            if (categoryId != null && categoryId < 1)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分类无效");
            for (Long price : Arrays.asList(minPriceCent, maxPriceCent))
                if (price != null && (price < 0 || price > SearchContract.MAX_PRICE))
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "价格超出范围");
            if (minPriceCent != null && maxPriceCent != null && minPriceCent > maxPriceCent)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "最低价不能高于最高价");
            // Relevance needs a keyword; without one it is the same as latest.
            if ("relevance".equals(sort) && q.isEmpty()) sort = "latest";
            return new Criteria(q, categoryId, minPriceCent, maxPriceCent, sort, size);
        }

        String digest() {
            String canonical = String.join("\u0000", "v1", q, String.valueOf(categoryId), String.valueOf(minPriceCent),
                String.valueOf(maxPriceCent), sort);
            try {
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(hash, 0, 16);
            } catch (java.security.NoSuchAlgorithmException ex) {
                throw new IllegalStateException(ex);
            }
        }
    }

    record SearchItem(@JsonUnwrapped Listing listing, Highlighter.Highlight highlight) {}

    /**
     * reset=true means an Elasticsearch cursor could not be continued and these items are a new
     * first page from MySQL. sort is the order actually applied. total is approximate and only on
     * the first Elasticsearch page.
     */
    record Results(List<SearchItem> items, boolean degraded, String nextCursor, boolean reset, String sort, Long total) {}

    record Suggestion(String id, String title, List<Highlighter.Segment> segments) {}

    record Suggestions(List<Suggestion> items, boolean degraded) {}

    record Release(String cursor) {}

    private long campus(StudentSession student) {
        Long campus = listings.campusOf(student.userId());
        if (campus == null) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "用户尚未关联校区");
        return campus;
    }

    @GetMapping("/listings")
    ApiResponse<Results> find(@AuthenticationPrincipal StudentSession student,
                              @RequestParam(defaultValue = "") String q,
                              @RequestParam(required = false) Long categoryId,
                              @RequestParam(required = false) Long minPriceCent,
                              @RequestParam(required = false) Long maxPriceCent,
                              @RequestParam(defaultValue = "latest") String sort,
                              @RequestParam(defaultValue = "20") int size,
                              @RequestParam(required = false) String cursor,
                              @RequestAttribute String requestId) {
        var criteria = Criteria.of(q, categoryId, minPriceCent, maxPriceCent, sort, size);
        return ApiResponse.ok(search(campus(student), criteria, cursor), requestId);
    }

    Results search(long campus, Criteria criteria, String cursor) {
        SearchCursor.State state = cursor == null || cursor.isEmpty() ? null : cursors.decode(cursor, campus, criteria.digest());
        if (state != null && SearchCursor.DATABASE.equals(state.kind())) return database(campus, criteria, state, false);
        try {
            return elastic(campus, criteria, state);
        } catch (FeignException failure) {
            if (failure.status() == 410) throw new ResponseStatusException(HttpStatus.GONE, "搜索结果已过期，请重新搜索");
            log.warn("Search unavailable, using MySQL: status={} {}", failure.status(), failure.getClass().getSimpleName());
            // Never mix orders: a broken Elasticsearch cursor restarts from the first MySQL page.
            return database(campus, criteria, null, state != null);
        }
    }

    private static <T> List<T> ordered(List<Long> ids, List<T> rows, Function<T, String> id) {
        Map<String, T> byId = rows.stream().collect(Collectors.toMap(id, r -> r, (a, b) -> a));
        var result = new ArrayList<T>();
        for (Long hit : ids) {
            T row = byId.get(Long.toString(hit));
            if (row != null) result.add(row);
        }
        return result;
    }

    private Results elastic(long campus, Criteria c, SearchCursor.State state) {
        String pit = state == null ? null : state.pit();
        String after = state == null ? null : state.after();
        var items = new ArrayList<Listing>();
        int target = c.size();
        Long total = null;
        boolean more = false;
        for (int round = 0; round < FILL_ROUNDS; round++) {
            // Later rounds only ask for what is missing, so the cursor never skips unreturned hits.
            int want = round == 0 ? c.size() : target - items.size();
            var page = search.listings(key, new SearchContract.Query(campus, c.q(), c.categoryId(),
                c.minPriceCent(), c.maxPriceCent(), c.sort(), want, pit, after));
            if (round == 0) {
                target = Math.min(c.size(), page.size());
                total = page.total();
            }
            if (!page.ids().isEmpty()) {
                var rows = listings.visible(campus, page.ids(), c.categoryId(), c.minPriceCent(), c.maxPriceCent());
                items.addAll(ordered(page.ids(), rows, Listing::id));
            }
            pit = page.pit();
            after = page.after();
            more = page.more();
            if (!more || items.size() >= target) break;
        }
        String next = more ? cursors.encode(new SearchCursor.State(SearchCursor.ELASTIC, campus, c.digest(), c.sort(),
            cursors.now() + SearchCursor.ELASTIC_SECONDS, pit, after)) : null;
        return new Results(items.stream().map(l -> new SearchItem(l, Highlighter.of(l, c.q()))).toList(),
            false, next, false, c.sort(), total);
    }

    private Results database(long campus, Criteria c, SearchCursor.State state, boolean reset) {
        LocalDateTime time = null;
        Long id = null;
        if (state != null) {
            var after = json.readTree(state.after());
            time = LocalDateTime.ofEpochSecond(Math.floorDiv(after.get(0).asLong(), 1000),
                (int) Math.floorMod(after.get(0).asLong(), 1000) * 1_000_000, ZoneOffset.UTC);
            id = after.get(1).asLong();
        }
        var rows = listings.browse(campus, c.q(), c.categoryId(), c.minPriceCent(), c.maxPriceCent(), time, id, c.size() + 1);
        boolean more = rows.size() > c.size();
        var items = more ? rows.subList(0, c.size()) : rows;
        String next = null;
        if (more) {
            Listing last = items.getLast();
            long millis = last.publishedAt().toInstant(ZoneOffset.UTC).toEpochMilli();
            next = cursors.encode(new SearchCursor.State(SearchCursor.DATABASE, campus, c.digest(), c.sort(),
                cursors.now() + SearchCursor.DATABASE_SECONDS, null, "[" + millis + "," + last.id() + "]"));
        }
        return new Results(items.stream().map(l -> new SearchItem(l, Highlighter.of(l, c.q()))).toList(),
            true, next, reset, "latest", null);
    }

    @GetMapping("/suggest")
    ApiResponse<Suggestions> suggest(@AuthenticationPrincipal StudentSession student,
                                     @RequestParam(defaultValue = "") String q, @RequestAttribute String requestId) {
        q = q.strip();
        if (q.length() > SearchContract.MAX_QUERY)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "关键词最多 100 个字符");
        if (q.isEmpty()) return ApiResponse.ok(new Suggestions(List.of(), false), requestId);
        return ApiResponse.ok(suggestions(campus(student), q), requestId);
    }

    Suggestions suggestions(long campus, String q) {
        List<Listing> rows;
        boolean degraded = false;
        try {
            var ids = Arrays.asList(search.suggest(key, new SearchContract.Suggest(campus, q, 10)));
            rows = ids.isEmpty() ? List.of() : ordered(ids, listings.visible(campus, ids, null, null, null), Listing::id);
        } catch (FeignException unavailable) {
            degraded = true;
            rows = listings.suggest(campus, q, SUGGESTIONS);
        }
        var seen = new HashSet<String>();
        var items = new ArrayList<Suggestion>();
        for (Listing row : rows) {
            if (items.size() == SUGGESTIONS) break;
            if (seen.add(row.title())) items.add(new Suggestion(row.id(), row.title(), Highlighter.segments(row.title(), q)));
        }
        return new Suggestions(items, degraded);
    }

    /** Lets the page close a point in time early when the criteria change. Best effort. */
    @PostMapping("/release")
    ApiResponse<Void> release(@AuthenticationPrincipal StudentSession student, @RequestBody Release body,
                              @RequestAttribute String requestId) {
        var state = cursors.decode(body.cursor(), campus(student), null);
        if (SearchCursor.ELASTIC.equals(state.kind()) && state.pit() != null) {
            try {
                search.release(key, new SearchContract.Release(state.pit()));
            } catch (FeignException ignored) {
                // keep_alive releases it
            }
        }
        return ApiResponse.ok(null, requestId);
    }
}
