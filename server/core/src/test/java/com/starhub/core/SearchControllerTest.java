package com.starhub.core;

import com.starhub.common.SearchContract;
import feign.FeignException;
import feign.Request;
import feign.Response;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class SearchControllerTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicLong clock = new AtomicLong(1_800_000_000_000L);
    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 1, 8, 0);

    private static FeignException status(int code) {
        var request = Request.create(Request.HttpMethod.POST, "http://starhub-search/internal/search/listings",
            Map.of(), new byte[0], StandardCharsets.UTF_8, null);
        return FeignException.errorStatus("SearchClient#listings", Response.builder().status(code).reason("x")
            .request(request).headers(Map.of()).build());
    }

    /** Elasticsearch stand-in: a fixed ordered hit list, PIT ids renewed on every page. */
    static class FakeSearch implements SearchClient {
        final List<Long> hits;
        int limit = 50, calls, renewals;
        RuntimeException failure;
        final List<SearchContract.Query> queries = new ArrayList<>();
        final List<String> released = new ArrayList<>();
        Long[] suggestions = new Long[0];

        FakeSearch(List<Long> hits) { this.hits = hits; }

        public SearchContract.Page listings(String key, SearchContract.Query q) {
            assertEquals("test-key-0123456789abcdef0123456789", key);
            calls++;
            queries.add(q);
            if (failure != null) throw failure;
            int from = q.after() == null ? 0 : Integer.parseInt(q.after().replaceAll("[\\[\\]]", "")) + 1;
            int size = Math.min(q.size(), limit);
            var ids = hits.subList(Math.min(from, hits.size()), Math.min(from + size, hits.size()));
            boolean more = ids.size() == size;
            String pit = more ? "pit-renewed-" + (++renewals) : null;
            return new SearchContract.Page(List.copyOf(ids), pit, more ? "[" + (from + ids.size() - 1) + "]" : null,
                more, size, q.after() == null ? (long) hits.size() : null);
        }

        public Long[] suggest(String key, SearchContract.Suggest request) {
            if (failure != null) throw failure;
            return suggestions;
        }

        public void release(String key, SearchContract.Release request) { released.add(request.pit()); }
    }

    /** MySQL stand-in. Invisible ids are dropped and rows come back in id order, not hit order. */
    static class Db extends StubListings {
        final Set<Long> invisible = new HashSet<>();
        final List<String> browseCalls = new ArrayList<>();
        int visibleCalls;

        @Override public Long campusOf(long userId) { return userId == 42 ? 7L : 8L; }

        @Override public List<Listing> visible(long campus, List<Long> ids, Long cat, Long min, Long max) {
            visibleCalls++;
            return ids.stream().filter(id -> !invisible.contains(id)).sorted()
                .map(id -> item(id, campus, "银色头戴式降噪耳机 " + id, "图书馆南门可试戴，耳机附收纳包", 1000 + id,
                    BASE.minusMinutes(id))).toList();
        }

        @Override public List<Listing> browse(long campus, String q, Long cat, Long min, Long max,
                                             LocalDateTime afterTime, Long afterId, int limit) {
            browseCalls.add(afterTime + "/" + afterId + "/" + limit);
            long start = afterId == null ? 1 : afterId + 1;
            var rows = new ArrayList<Listing>();
            for (long id = start; id < start + limit && id <= 30; id++)
                rows.add(item(id, campus, "台灯 " + id, "宿舍可取", 500, BASE.minusMinutes(id)));
            return rows;
        }

        @Override public List<Listing> suggest(long campus, String q, int limit) {
            return List.of(item(1, campus, "台灯", "", 1, BASE), item(2, campus, "台灯", "", 1, BASE),
                item(3, campus, "阅读台灯", "", 1, BASE));
        }
    }

    private SearchController controller(Db db, FakeSearch search) {
        String key = "test-key-0123456789abcdef0123456789";
        return new SearchController(db, search, key, new SearchCursor(key, json, clock::get), json);
    }

    private static SearchController.Criteria criteria(String q, String sort, int size) {
        return SearchController.Criteria.of(q, null, null, null, sort, size);
    }

    private static List<String> ids(SearchController.Results results) {
        return results.items().stream().map(i -> i.listing().id()).toList();
    }

    @Test void pagesThroughEveryVisibleHitOnceInSearchOrder() {
        var hits = new ArrayList<Long>();
        for (long i = 45; i >= 1; i--) hits.add(i);
        var db = new Db();
        db.invisible.addAll(List.of(44L, 30L, 29L, 3L));
        var search = new FakeSearch(hits);
        var api = controller(db, search);
        var seen = new ArrayList<String>();
        String cursor = null;
        int pages = 0;
        do {
            var page = api.search(7, criteria("", "latest", 10), cursor);
            assertFalse(page.degraded());
            if (page.nextCursor() != null) assertEquals(10, page.items().size(), "fill rounds top up filtered pages");
            seen.addAll(ids(page));
            cursor = page.nextCursor();
            pages++;
        } while (cursor != null && pages < 20);
        var expected = hits.stream().filter(id -> !db.invisible.contains(id)).map(String::valueOf).toList();
        assertEquals(expected, seen);
        assertEquals(seen.size(), new HashSet<>(seen).size());
        assertTrue(search.queries.stream().skip(1).allMatch(q -> q.pit() == null || q.pit().startsWith("pit-renewed-")),
            "the newest PIT id is always sent back");
        assertTrue(search.queries.stream().allMatch(q -> q.campus() == 7));
    }

    @Test void dynamicLimitCapsEachPage() {
        var hits = List.of(5L, 4L, 3L, 2L, 1L);
        var db = new Db();
        db.invisible.add(5L);
        var search = new FakeSearch(hits);
        search.limit = 1;
        var page = controller(db, search).search(7, criteria("耳机", "latest", 20), null);
        assertEquals(List.of("4"), ids(page));
        assertNotNull(page.nextCursor());
    }

    @Test void cursorIsBoundToCampusCriteriaAndExpiry() {
        var api = controller(new Db(), new FakeSearch(List.of(3L, 2L, 1L)));
        String cursor = api.search(7, criteria("耳机", "latest", 1), null).nextCursor();
        assertNotNull(cursor);
        assertEquals(400, assertThrows(ResponseStatusException.class,
            () -> api.search(8, criteria("耳机", "latest", 1), cursor)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
            () -> api.search(7, criteria("台灯", "latest", 1), cursor)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
            () -> api.search(7, criteria("耳机", "price_asc", 1), cursor)).getStatusCode().value());
        char[] chars = cursor.toCharArray();
        chars[5] = chars[5] == 'A' ? 'B' : 'A';
        assertEquals(400, assertThrows(ResponseStatusException.class,
            () -> api.search(7, criteria("耳机", "latest", 1), new String(chars))).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
            () -> api.search(7, criteria("耳机", "latest", 1), "not-a-cursor")).getStatusCode().value());
        // Page size is not part of the binding; a different size may continue the same result set.
        assertEquals(List.of("2"), ids(api.search(7, criteria("耳机", "latest", 1), cursor)));
        clock.addAndGet((SearchCursor.ELASTIC_SECONDS + 1) * 1000);
        assertEquals(410, assertThrows(ResponseStatusException.class,
            () -> api.search(7, criteria("耳机", "latest", 1), cursor)).getStatusCode().value());
    }

    @Test void expiredPointInTimeIsGone() {
        var search = new FakeSearch(List.of(3L, 2L, 1L));
        var api = controller(new Db(), search);
        String cursor = api.search(7, criteria("", "latest", 1), null).nextCursor();
        search.failure = status(410);
        var error = assertThrows(ResponseStatusException.class, () -> api.search(7, criteria("", "latest", 1), cursor));
        assertEquals(410, error.getStatusCode().value());
        assertTrue(error.getReason().contains("重新搜索"));
    }

    @Test void unavailableSearchRestartsFromMysqlAndContinuesWithKeyset() {
        var search = new FakeSearch(List.of(9L, 8L, 7L));
        var db = new Db();
        var api = controller(db, search);
        String esCursor = api.search(7, criteria("台灯", "price_desc", 1), null).nextCursor();
        search.failure = status(503);
        var first = api.search(7, criteria("台灯", "price_desc", 1), esCursor);
        assertTrue(first.degraded());
        assertTrue(first.reset(), "the Elasticsearch cursor is dropped, not continued");
        assertEquals("latest", first.sort());
        assertEquals(List.of("1"), ids(first));
        assertEquals("null/null/2", db.browseCalls.getFirst());
        // The MySQL cursor stays in MySQL even when search recovers, so the order never mixes.
        search.failure = null;
        int before = search.calls;
        var second = api.search(7, criteria("台灯", "price_desc", 1), first.nextCursor());
        assertEquals(before, search.calls);
        assertTrue(second.degraded());
        assertFalse(second.reset());
        assertEquals(List.of("2"), ids(second));
        assertEquals(BASE.minusMinutes(1) + "/1/2", db.browseCalls.get(1));
        // Connection refused before any cursor: plain degraded first page.
        search.failure = new feign.RetryableException(-1, "refused", Request.HttpMethod.POST, (Long) null,
            Request.create(Request.HttpMethod.POST, "http://x", Map.of(), null, null, null));
        var fresh = api.search(7, criteria("", "latest", 5), null);
        assertTrue(fresh.degraded());
        assertFalse(fresh.reset());
    }

    @Test void validatesCriteriaAndTreatsRelevanceWithoutKeywordAsLatest() {
        assertEquals("latest", criteria("  ", "relevance", 20).sort());
        assertEquals("relevance", criteria("耳机", "relevance", 20).sort());
        assertEquals("耳机", criteria("  耳机 ", "latest", 20).q());
        for (Runnable bad : List.<Runnable>of(
                () -> criteria("x".repeat(101), "latest", 20),
                () -> criteria("", "price", 20),
                () -> criteria("", "latest", 0),
                () -> criteria("", "latest", 51),
                () -> SearchController.Criteria.of("", 0L, null, null, "latest", 20),
                () -> SearchController.Criteria.of("", null, -1L, null, "latest", 20),
                () -> SearchController.Criteria.of("", null, 500L, 100L, "latest", 20)))
            assertEquals(400, assertThrows(ResponseStatusException.class, bad::run).getStatusCode().value());
        assertNotEquals(criteria("耳机", "latest", 20).digest(), criteria("耳机 ", "price_asc", 20).digest());
        assertEquals(criteria("耳机", "latest", 20).digest(), criteria(" 耳机", "latest", 50).digest());
    }

    @Test void serialisesFlatItemsWithTextHighlights() {
        var page = controller(new Db(), new FakeSearch(List.of(1L))).search(7, criteria("耳机", "latest", 5), null);
        var tree = json.readTree(json.writeValueAsString(page));
        var item = tree.at("/items/0");
        assertEquals("1", item.get("id").asString(), "listing fields stay at the top level for old clients");
        assertTrue(item.has("images"));
        assertFalse(item.has("imageKeys"));
        assertFalse(item.has("listing"));
        assertEquals("耳机", item.at("/highlight/title/1/text").asString());
        assertTrue(item.at("/highlight/title/1/hit").asBoolean());
        assertTrue(item.at("/highlight/titleHit").asBoolean());
        assertEquals(1, tree.get("total").asLong());
    }

    @Test void suggestionsAreRecheckedDedupedAndDegrade() {
        var search = new FakeSearch(List.of());
        search.suggestions = new Long[]{3L, 1L, 2L};
        var db = new Db();
        db.invisible.add(2L);
        var api = controller(db, search);
        var result = api.suggestions(7, "降噪");
        assertFalse(result.degraded());
        assertEquals(List.of("3", "1"), result.items().stream().map(SearchController.Suggestion::id).toList());
        search.failure = status(503);
        var fallback = api.suggestions(7, "台灯");
        assertTrue(fallback.degraded());
        assertEquals(List.of("台灯", "阅读台灯"), fallback.items().stream().map(SearchController.Suggestion::title).toList());
    }
}
