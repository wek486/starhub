package com.starhub.core;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.apache.ibatis.cache.CacheKey;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.springframework.stereotype.Component;

/**
 * Counts statements MyBatis actually sends, by mapper method. Lets a benchmark separate
 * login (StudentMapper.find), campus checks (ListingMapper.campusOf) and detail reads
 * (ListingMapper.findOne). JdbcTemplate statements are not included.
 */
@Component
@Intercepts({
    @Signature(type = Executor.class, method = "query",
        args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class}),
    @Signature(type = Executor.class, method = "query",
        args = {MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class, CacheKey.class, BoundSql.class}),
    @Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class})})
public class SqlCounter implements Interceptor {
    private final ConcurrentHashMap<String, LongAdder> counts = new ConcurrentHashMap<>();

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        var statement = (MappedStatement) invocation.getArgs()[0];
        String id = statement.getId();
        int dot = id.lastIndexOf('.', id.lastIndexOf('.') - 1);
        counts.computeIfAbsent(dot < 0 ? id : id.substring(dot + 1), k -> new LongAdder()).increment();
        return invocation.proceed();
    }

    Map<String, Long> snapshot() {
        var result = new TreeMap<String, Long>();
        counts.forEach((k, v) -> result.put(k, v.sum()));
        return result;
    }

    void reset() {
        counts.clear();
    }
}
