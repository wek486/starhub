package com.starhub.marketing;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** H2 (MySQL mode) loaded from the real infra/marketing.sql, as in ClaimWorkerTest. */
final class TestDb implements AutoCloseable {
    final JdbcDataSource source = new JdbcDataSource();
    final JdbcTemplate db;
    final DataSourceTransactionManager tx;
    private final java.sql.Connection keeper;

    TestDb() throws Exception {
        source.setURL("jdbc:h2:mem:mkt" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;LOCK_TIMEOUT=20000;DB_CLOSE_DELAY=-1");
        source.setUser("sa");
        source.setPassword("");
        keeper = source.getConnection();
        var ddl = new JdbcTemplate(new SingleConnectionDataSource(keeper, true));
        ddl.execute("CREATE ALIAS UTC_TIMESTAMP FOR 'com.starhub.marketing.H2Clock.utc'");
        String sql = Files.readString(Path.of("../../infra/marketing.sql"));
        for (String statement : sql.replaceAll("(?m)^--.*$", "").split(";")) {
            String s = statement.strip();
            if (s.isEmpty() || s.startsWith("CREATE DATABASE") || s.startsWith("USE ")) continue;
            ddl.execute(s);
        }
        db = new JdbcTemplate(source);
        tx = new DataSourceTransactionManager(source);
    }

    void campaign(long id, long shop, int total, int remaining, Instant start, Instant end, Instant expires) {
        db.update("""
            INSERT INTO campaign(id,shop_id,campus_id,title,description,start_at,end_at,voucher_expires_at,total,remaining,
                state,version,warmed_at,created_by,updated_by,created_at,updated_at)
            VALUES(?,?,?,'测试券','',?,?,?,?,?,'LIVE',1,UTC_TIMESTAMP(3),1,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
            """, id, shop, shop, Campaigns.db(start), Campaigns.db(end), Campaigns.db(expires), total, remaining);
    }

    void voucher(long id, long campaign, long user, String code, Instant expires) {
        db.update("""
            INSERT INTO voucher(id,campaign_id,user_id,request_id,code,state,expires_at,created_at)
            VALUES(?,?,?,?,?,'ISSUED',?,UTC_TIMESTAMP(3))
            """, id, campaign, user, campaign + "." + UUID.randomUUID().toString().replace("-", ""), code,
                Campaigns.db(expires));
    }

    String url() {
        return source.getURL();
    }

    long count(String sql, Object... args) {
        return db.queryForObject(sql, Long.class, args);
    }

    @Override
    public void close() throws Exception {
        keeper.close();
    }
}
