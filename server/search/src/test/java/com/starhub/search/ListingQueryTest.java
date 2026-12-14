package com.starhub.search;

import com.starhub.common.SearchContract;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class ListingQueryTest {
    private final ObjectMapper json = new ObjectMapper();

    private static SearchContract.Query query(String q, String sort, String pit, String after) {
        return new SearchContract.Query(1, q, null, null, null, sort, 20, pit, after);
    }

    @Test void rejectsOutOfContractInput() {
        ListingQuery.validate(query("耳机", "latest", null, null), json);
        for (var bad : List.of(
                new SearchContract.Query(0, "", null, null, null, "latest", 20, null, null),
                new SearchContract.Query(1, "x".repeat(101), null, null, null, "latest", 20, null, null),
                new SearchContract.Query(1, "", null, null, null, "_score", 20, null, null),
                new SearchContract.Query(1, "", null, null, null, "latest", 51, null, null),
                new SearchContract.Query(1, "", 0L, null, null, "latest", 20, null, null),
                new SearchContract.Query(1, "", null, 500L, 100L, "latest", 20, null, null),
                new SearchContract.Query(1, "", null, -1L, null, "latest", 20, null, null),
                query("", "latest", "abcdefgh12", null),
                query("", "latest", "bad pit with spaces", "[1]"),
                query("", "latest", "abcdefgh12", "{\"query\":{\"match_all\":{}}}"),
                query("", "latest", "abcdefgh12", "[{\"a\":1}]"),
                query("", "latest", "abcdefgh12", "[1,2,3,4,5,6]")))
            assertThrows(IllegalArgumentException.class, () -> ListingQuery.validate(bad, json), bad.toString());
    }

    @Test void everySortEndsWithUniqueId() {
        for (String sort : SearchContract.SORTS) {
            var keys = ListingQuery.sort(sort);
            var last = (Map<?, ?>) keys.get(keys.size() - 1);
            assertTrue(last.containsKey("id"), sort);
        }
        assertEquals("latest", ListingQuery.effectiveSort("relevance", ""));
        assertEquals("relevance", ListingQuery.effectiveSort("relevance", "耳机"));
    }

    @Test void forcesCampusAndOnSaleAndEscapesWildcards() {
        var body = json.valueToTree(ListingQuery.body(
            new SearchContract.Query(7, " a*b?c\\ ", 2L, 100L, 900L, "price_asc", 20, "pitpitpit", "[100,5]"),
            20, "pitpitpit", json.readTree("[100,5]"), false));
        var filters = body.at("/query/bool/filter");
        assertEquals("7", filters.get(0).at("/term/campusId").asString());
        assertEquals("ON_SALE", filters.get(1).at("/term/status").asString());
        assertEquals("2", filters.get(2).at("/term/categoryId").asString());
        assertEquals(100, filters.get(3).at("/range/priceCent/gte").asLong());
        assertEquals(900, filters.get(3).at("/range/priceCent/lte").asLong());
        assertEquals("*a\\*b\\?c\\\\*", filters.get(4).at("/bool/should/0/wildcard/title.raw/value").asString());
        assertTrue(filters.get(4).at("/bool/should/0/wildcard/title.raw/case_insensitive").asBoolean());
        assertEquals("pitpitpit", body.at("/pit/id").asString());
        assertEquals("[100,5]", body.get("search_after").toString());
        assertFalse(body.get("track_total_hits").asBoolean());
        assertTrue(body.at("/query/bool/should").isMissingNode(), "only relevance scores");
    }

    /** Fake Elasticsearch: two documents per page, a renewed PIT id, then a final short page. */
    @Test void pagesWithPointInTimeAndReleasesOnLastPage() throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String path = exchange.getRequestMethod() + " " + exchange.getRequestURI();
            requests.add(path + " " + body);
            int status = 200;
            String reply;
            if (path.startsWith("POST /listings/_pit")) reply = "{\"id\":\"pit-one-aaaa\"}";
            else if (path.equals("DELETE /_pit")) reply = "{\"succeeded\":true}";
            else if (body.contains("\"pit-expired-x\"")) {
                status = 404;
                reply = "{\"error\":{\"root_cause\":[{\"type\":\"search_context_missing_exception\"}]},\"status\":404}";
            } else if (!body.contains("search_after"))
                reply = "{\"pit_id\":\"pit-two-bbbb\",\"hits\":{\"total\":{\"value\":3},\"hits\":[{\"_id\":\"9\",\"sort\":[30,9,1]},{\"_id\":\"8\",\"sort\":[20,8,2]},{\"_id\":\"7\",\"sort\":[10,7,3]}]}}";
            else reply = "{\"pit_id\":\"pit-two-bbbb\",\"hits\":{\"hits\":[{\"_id\":\"7\",\"sort\":[10,7,3]}]}}";
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        String key = "k".repeat(32);
        var env = new StandardEnvironment();
        var config = new HashMap<String, Object>();
        config.put("starhub.search.replica", "true");
        config.put("starhub.search.limit", "2");
        config.put("STARHUB_INTERNAL_KEY", key);
        config.put("STARHUB_ES", "http://127.0.0.1:" + server.getAddress().getPort());
        config.put("STARHUB_INDEX", "listings");
        config.put("spring.rabbitmq.host", "127.0.0.1");
        config.put("spring.rabbitmq.port", "1");
        config.put("spring.rabbitmq.username", "t");
        config.put("spring.rabbitmq.password", "t");
        config.put("spring.rabbitmq.virtual-host", "/");
        env.getPropertySources().addFirst(new MapPropertySource("test", config));
        var app = new SearchApplication(env, null, json);
        try {
            assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> app.listings("wrong", query("", "latest", null, null))).getStatusCode().value());
            // Requested 20, dynamic limit 2 caps the page.
            var first = app.listings(key, query("", "latest", null, null));
            assertEquals(List.of(9L, 8L), first.ids());
            assertEquals(2, first.size());
            assertEquals(Long.valueOf(3), first.total());
            assertEquals("pit-two-bbbb", first.pit(), "renewed PIT id must be carried forward");
            assertEquals("[20,8,2]", first.after());
            var last = app.listings(key, query("", "latest", first.pit(), first.after()));
            assertEquals(List.of(7L), last.ids());
            assertFalse(last.more());
            assertNull(last.pit());
            assertTrue(requests.stream().anyMatch(r -> r.startsWith("DELETE /_pit") && r.contains("pit-two-bbbb")),
                "last page closes the point in time");
            JsonNode sent = json.readTree(requests.stream().filter(r -> r.contains("search_after")).findFirst()
                .orElseThrow().split(" ", 3)[2]);
            assertEquals("[20,8,2]", sent.get("search_after").toString());
            assertEquals(410, assertThrows(ResponseStatusException.class,
                () -> app.listings(key, query("", "latest", "pit-expired-x", "[1,2]"))).getStatusCode().value());
        } finally {
            app.stop();
            server.stop(0);
        }
    }
}
