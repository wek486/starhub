package com.starhub.common;

import java.util.List;
import java.util.Set;

/**
 * Internal Core → Search contract. Core resolves the campus from the authenticated user and
 * only sends structured fields; the search service builds every Elasticsearch query itself.
 * {@code pit} and {@code after} are opaque values produced by the search service and carried
 * back inside Core's signed cursor.
 */
public final class SearchContract {
    private SearchContract() {}

    public static final Set<String> SORTS = Set.of("latest", "relevance", "price_asc", "price_desc");
    public static final int MAX_QUERY = 100;
    public static final int MAX_PAGE = 50;
    public static final long MAX_PRICE = 99_999_999L;

    public record Query(long campus, String q, Long categoryId, Long minPriceCent, Long maxPriceCent,
                        String sort, int size, String pit, String after) {}

    /** {@code pit} and {@code after} are null on the last page; the point in time is already closed. */
    public record Page(List<Long> ids, String pit, String after, boolean more, int size, Long total) {}

    public record Suggest(long campus, String q, int size) {}

    public record Release(String pit) {}
}
