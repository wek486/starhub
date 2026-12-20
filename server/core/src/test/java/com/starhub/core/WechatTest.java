package com.starhub.core;

import java.nio.file.*;
import java.sql.Timestamp;
import java.util.*;
import java.util.concurrent.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

public class WechatTest {
    public static Timestamp now(int precision) { return new Timestamp(System.currentTimeMillis()); }

    @Test void identityAndExchangeFailures() {
        var json=new ObjectMapper();
        var wx=new WechatExchange("wx1","test",json);
        var other=new WechatExchange("wx2","test",json);
        String payload="{\"openid\":\"CaseSensitive\",\"session_key\":\"test\"}";
        assertNotEquals(wx.identity(payload),other.identity(payload));
        assertNotEquals(wx.identity(payload),wx.identity(payload.toLowerCase(Locale.ROOT)));
        assertEquals(64,wx.identity(payload).length());
        assertThrows(ResponseStatusException.class,()->new WechatExchange("","",json).exchange("test"));
        for (String body:List.of("{}","{\"openid\":123}","{\"errcode\":40029}","{\"errcode\":45011}",
                "{\"errcode\":-1,\"openid\":\"valid\"}"))
            assertThrows(ResponseStatusException.class,()->wx.identity(body));
    }

    @Test void registrationIsAtomicAndCampusIsStable() throws Exception {
        var ds=new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:wechat;MODE=MySQL;LOCK_TIMEOUT=10000;DB_CLOSE_DELAY=-1");
        var db=new JdbcTemplate(ds);
        db.execute("CREATE ALIAS UTC_TIMESTAMP FOR 'com.starhub.core.WechatTest.now'");
        for (var ddl:Files.readString(Path.of("../../infra/schema.sql")).split(";"))
            if (ddl.strip().matches("(?s)CREATE TABLE IF NOT EXISTS (campus|app_user|student_account).*")) db.execute(ddl);
        db.execute("ALTER TABLE student_account ADD COLUMN password_set BOOLEAN NOT NULL DEFAULT TRUE");
        for (var ddl:Files.readString(Path.of("../../infra/v23.sql")).split(";"))
            if (ddl.strip().startsWith("CREATE TABLE")) db.execute(ddl.replace(" CHARACTER SET ascii COLLATE ascii_bin",""));
        db.update("INSERT INTO campus VALUES(1,'A'),(2,'B')");
        var service=new WechatAccounts(db,new DataSourceTransactionManager(ds),new BCryptPasswordEncoder(4));
        String id="a".repeat(64);
        assertNull(service.resolve(id,null));
        assertThrows(ResponseStatusException.class,()->service.resolve(id,3L));
        try (var pool=Executors.newFixedThreadPool(5)) {
            var jobs=new ArrayList<Future<Long>>();
            for (int i=0;i<5;i++) jobs.add(pool.submit(()->service.resolve(id,1L)));
            for (var job:jobs) assertEquals(jobs.getFirst().get(),job.get());
        }
        long user=service.resolve(id,2L);
        assertTrue(service.bound(user));
        assertEquals(1,db.queryForObject("SELECT campus_id FROM app_user",Integer.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM student_account",Integer.class));
        assertFalse(db.queryForObject("SELECT password_set FROM student_account",Boolean.class),"WeChat accounts start without a password");
        service.bind(user,id);
        assertThrows(ResponseStatusException.class,()->service.bind(user,"b".repeat(64)));
        db.update("INSERT INTO app_user VALUES(2,2)");
        assertThrows(ResponseStatusException.class,()->service.bind(2L,id));
        service.bind(2L,"b".repeat(64));
        assertEquals(2L,service.resolve("b".repeat(64),null));
        // V0.24 rebind: the account swaps its own WeChat, never takes over another account's.
        assertThrows(ResponseStatusException.class,()->service.bind(2L,id,true));
        service.bind(2L,"c".repeat(64),true);
        assertNull(service.resolve("b".repeat(64),null));
        assertEquals(2L,service.owner("c".repeat(64)));
        assertNotNull(service.boundAt(2L));
        assertEquals(1,service.unbind(2L));
        assertFalse(service.bound(2L));
    }
}
