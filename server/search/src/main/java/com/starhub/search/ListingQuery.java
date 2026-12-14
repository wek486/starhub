package com.starhub.search;

import com.starhub.common.SearchContract;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static java.util.Map.of;

/** Builds every Elasticsearch body from validated, structured fields. Never forwards raw client DSL. */
final class ListingQuery {
    static final String KEEP_ALIVE = "5m";
    private static final java.util.regex.Pattern PIT = java.util.regex.Pattern.compile("[A-Za-z0-9+/=_-]{8,4096}");

    private ListingQuery() {}

    static String normalize(String q) {
        return q == null ? "" : q.strip();
    }

    /** Rejects anything outside the contract with IllegalArgumentException (mapped to 400). */
    static void validate(SearchContract.Query query, ObjectMapper json) {
        if (query.campus() <= 0) throw new IllegalArgumentException("campus");
        if (normalize(query.q()).length() > SearchContract.MAX_QUERY) throw new IllegalArgumentException("q");
        if (!SearchContract.SORTS.contains(query.sort())) throw new IllegalArgumentException("sort");
        if (query.size() < 1 || query.size() > SearchContract.MAX_PAGE) throw new IllegalArgumentException("size");
        if (query.categoryId() != null && query.categoryId() <= 0) throw new IllegalArgumentException("category");
        for (Long price : Arrays.asList(query.minPriceCent(), query.maxPriceCent()))
            if (price != null && (price < 0 || price > SearchContract.MAX_PRICE)) throw new IllegalArgumentException("price");
        if (query.minPriceCent() != null && query.maxPriceCent() != null && query.minPriceCent() > query.maxPriceCent())
            throw new IllegalArgumentException("price range");
        if ((query.pit() == null) != (query.after() == null)) throw new IllegalArgumentException("cursor");
        if (query.pit() != null) {
            if (!PIT.matcher(query.pit()).matches()) throw new IllegalArgumentException("pit");
            after(query.after(), json);
        }
    }

    /** search_after values are a short array of scalars that came from a previous response. */
    static JsonNode after(String raw, ObjectMapper json) {
        if (raw == null) return null;
        JsonNode node;
        try {
            node = json.readTree(raw);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("after", invalid);
        }
        if (node == null || !node.isArray() || node.isEmpty() || node.size() > 5) throw new IllegalArgumentException("after");
        for (JsonNode value : node) {
            if (!(value.isNumber() || value.isString() && value.asString().length() <= 64))
                throw new IllegalArgumentException("after");
        }
        return node;
    }

    static String wildcard(String q) {
        return "*" + q.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?") + "*";
    }

    /** The text filter is a case-insensitive substring on title or description, matching MySQL LOCATE. */
    static List<Object> filters(long campus, String q, Long category, Long min, Long max) {
        var filters = new ArrayList<Object>();
        filters.add(of("term", of("campusId", Long.toString(campus))));
        filters.add(of("term", of("status", "ON_SALE")));
        if (category != null) filters.add(of("term", of("categoryId", Long.toString(category))));
        if (min != null || max != null) {
            var range = new LinkedHashMap<String, Object>();
            if (min != null) range.put("gte", min);
            if (max != null) range.put("lte", max);
            filters.add(of("range", of("priceCent", range)));
        }
        if (!q.isEmpty()) {
            String pattern = wildcard(q);
            filters.add(of("bool", of("minimum_should_match", 1, "should", List.of(
                of("wildcard", of("title.raw", of("value", pattern, "case_insensitive", true))),
                of("wildcard", of("description.raw", of("value", pattern, "case_insensitive", true)))))));
        }
        return filters;
    }

    /** Relevance is only a ranking signal; membership is decided by the filters above. */
    static List<Object> scoring(String q) {
        return List.of(
            of("match_phrase", of("title", of("query", q, "boost", 6))),
            of("match", of("title", of("query", q, "boost", 3))),
            of("match", of("description", of("query", q))));
    }

    /** Effective sort. Relevance without a keyword is the same as latest. */
    static String effectiveSort(String sort, String q) {
        return "relevance".equals(sort) && q.isEmpty() ? "latest" : sort;
    }

    /** Every sort ends with the unique id so equal times or prices page deterministically. */
    static List<Object> sort(String sort) {
        return switch (sort) {
            case "latest" -> List.of(of("publishedAt", "desc"), of("id", "desc"));
            case "relevance" -> List.of(of("_score", "desc"), of("publishedAt", "desc"), of("id", "desc"));
            case "price_asc" -> List.of(of("priceCent", "asc"), of("id", "asc"));
            case "price_desc" -> List.of(of("priceCent", "desc"), of("id", "desc"));
            default -> throw new IllegalArgumentException("sort");
        };
    }

    static Map<String, Object> body(SearchContract.Query query, int size, String pit, JsonNode after, boolean first) {
        String q = normalize(query.q());
        String sort = effectiveSort(query.sort(), q);
        var bool = new LinkedHashMap<String, Object>();
        bool.put("filter", filters(query.campus(), q, query.categoryId(), query.minPriceCent(), query.maxPriceCent()));
        if ("relevance".equals(sort)) bool.put("should", scoring(q));
        var body = new LinkedHashMap<String, Object>();
        body.put("size", size);
        body.put("_source", false);
        body.put("track_total_hits", first);
        body.put("query", of("bool", bool));
        body.put("sort", sort(sort));
        body.put("pit", of("id", pit, "keep_alive", KEEP_ALIVE));
        if (after != null) body.put("search_after", after);
        return body;
    }

    static Map<String, Object> suggest(SearchContract.Suggest request, int size) {
        String q = normalize(request.q());
        var bool = new LinkedHashMap<String, Object>();
        bool.put("filter", List.of(
            of("term", of("campusId", Long.toString(request.campus()))),
            of("term", of("status", "ON_SALE")),
            of("wildcard", of("title.raw", of("value", wildcard(q), "case_insensitive", true)))));
        bool.put("should", List.of(of("match_phrase_prefix", of("title", of("query", q)))));
        return of("size", size, "_source", false, "query", of("bool", bool),
            "sort", List.of(of("_score", "desc"), of("publishedAt", "desc"), of("id", "desc")));
    }

    static Map<String, Object> mappings() {
        var keyword = of("type", "keyword");
        // cjk emits overlapping bigrams for Chinese, which ranks 降噪耳机 better than single characters.
        var text = of("type", "text", "analyzer", "cjk", "fields", of("raw", keyword));
        return of("_meta", of("schema", SCHEMA),
            "properties", of("id", of("type", "long"), "campusId", keyword, "status", keyword,
                "categoryId", keyword, "title", text, "description", text, "priceCent", of("type", "long"),
                "publishedAt", of("type", "date"), "version", of("type", "long")));
    }

    static final int SCHEMA = 2;
}
