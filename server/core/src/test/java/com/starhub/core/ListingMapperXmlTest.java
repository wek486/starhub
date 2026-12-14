package com.starhub.core;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.*;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Parses the real mapper XML and renders dynamic SQL, without a database. */
class ListingMapperXmlTest {
    private static Configuration load() throws Exception {
        var config = new Configuration();
        config.setMapUnderscoreToCamelCase(true);
        for (String file : List.of("mapper/ListingMapper.xml", "mapper/PublishingMapper.xml")) {
            try (InputStream in = ListingMapperXmlTest.class.getClassLoader().getResourceAsStream(file)) {
                assertNotNull(in, file);
                new XMLMapperBuilder(in, config, file, config.getSqlFragments()).parse();
            }
        }
        return config;
    }

    private static String sql(Configuration config, String id, Map<String, Object> params) {
        return config.getMappedStatement("com.starhub.core.ListingMapper." + id).getBoundSql(params).getSql()
            .replaceAll("\\s+", " ");
    }

    @Test void degradedBrowseIsBoundedKeysetWithFilters() throws Exception {
        var config = load();
        var params = new HashMap<String, Object>();
        params.put("campusId", 1L);
        params.put("q", "耳机");
        params.put("categoryId", 2L);
        params.put("minPriceCent", 100L);
        params.put("maxPriceCent", null);
        params.put("afterTime", LocalDateTime.of(2026, 12, 1, 8, 0));
        params.put("afterId", 99L);
        params.put("limit", 21);
        String sql = sql(config, "browse", params);
        assertTrue(sql.contains("l.campus_id = ? AND l.status = 'ON_SALE'"), sql);
        assertTrue(sql.contains("AND l.category_id = ?"), sql);
        assertTrue(sql.contains("AND l.price_cent >= ?"), sql);
        assertFalse(sql.contains("l.price_cent <="), sql);
        assertTrue(sql.contains("LOCATE(?,l.title)>0 OR LOCATE(?,l.description)>0"), sql);
        assertTrue(sql.contains("(l.published_at < ? OR (l.published_at = ? AND l.id < ?))"), sql);
        assertTrue(sql.endsWith("ORDER BY l.published_at DESC, l.id DESC LIMIT ?"), sql);
        params.put("q", "");
        params.put("afterTime", null);
        String first = sql(config, "browse", params);
        assertFalse(first.contains("LOCATE"), first);
        assertFalse(first.contains("published_at <"), first);
    }

    @Test void batchRecheckUsesOneInQuery() throws Exception {
        var params = new HashMap<String, Object>();
        params.put("campusId", 1L);
        params.put("ids", List.of(3L, 1L, 2L));
        params.put("categoryId", null);
        params.put("minPriceCent", null);
        params.put("maxPriceCent", 500L);
        String sql = sql(load(), "visible", params);
        assertTrue(sql.contains("l.status = 'ON_SALE'"), sql);
        assertTrue(sql.contains("AND l.price_cent <= ?"), sql);
        assertTrue(sql.contains("AND l.id IN ( ? , ? , ? )"), sql);
    }
}
