package com.starhub.im;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** H2 (MySQL mode) loaded from the real infra/im.sql, plus a fake Core directory the tests can change. */
final class TestDb implements AutoCloseable {
    final JdbcDataSource source = new JdbcDataSource();
    final JdbcTemplate db;
    final DataSourceTransactionManager tx;
    private final java.sql.Connection keeper;

    final Map<Long, Directory.Listing> listings = new ConcurrentHashMap<>();
    final Map<Long, Directory.User> users = new ConcurrentHashMap<>();
    volatile boolean coreDown;

    TestDb() throws Exception {
        source.setURL("jdbc:h2:mem:im" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;LOCK_TIMEOUT=20000;DB_CLOSE_DELAY=-1");
        source.setUser("sa");
        source.setPassword("");
        keeper = source.getConnection();
        var ddl = new JdbcTemplate(new SingleConnectionDataSource(keeper, true));
        String sql = Files.readString(Path.of("../../infra/im.sql"))
                .replaceAll("(?s)-- mysql-upgrade-begin.*?-- mysql-upgrade-end", "");
        for (String statement : sql.replaceAll("(?m)^--.*$", "").split(";")) {
            String s = statement.strip();
            if (s.isEmpty() || s.startsWith("CREATE DATABASE") || s.startsWith("USE ")) continue;
            ddl.execute(s);
        }
        db = new JdbcTemplate(source);
        tx = new DataSourceTransactionManager(source);
        user(1, "student1", 1);
        user(2, "student2", 2);
        user(3, "student3", 1);
        user(4, "student4", 1);
        listing(101, 1, 3, "ON_SALE", "银色头戴式降噪耳机", 28900);
        listing(102, 1, 3, "ON_SALE", "复古旁轴胶片相机", 46000);
        listing(109, 1, 3, "PENDING", "待审样本", 100);
        listing(110, 1, 3, "SOLD", "已售样本", 100);
        listing(201, 2, 2, "ON_SALE", "数据结构与算法教材", 2600);
    }

    void user(long id, String name, long campus) {
        users.put(id, new Directory.User(id, name, campus));
    }

    void listing(long id, long campus, long seller, String status, String title, long price) {
        listings.put(id, new Directory.Listing(id, campus, seller, users.get(seller).name(), status, title, price, null));
    }

    void status(long id, String status) {
        var l = listings.get(id);
        listings.put(id, new Directory.Listing(l.id(), l.campusId(), l.sellerId(), l.sellerName(), status, l.title(), l.priceCent(), l.image()));
    }

    /** Listings are not cached in tests (ttl 0) so status changes apply at once. */
    Directory directory() {
        return new Directory(id -> {
            if (coreDown) throw new IllegalStateException("core down");
            return listings.get(id);
        }, id -> {
            if (coreDown) throw new IllegalStateException("core down");
            return users.get(id);
        }, 0, 0);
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
