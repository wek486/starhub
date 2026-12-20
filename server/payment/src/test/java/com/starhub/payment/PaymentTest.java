package com.starhub.payment;

import java.nio.file.*;
import java.net.http.*;
import java.net.URI;
import java.sql.Timestamp;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import org.springframework.boot.SpringApplication;
import org.springframework.jdbc.core.JdbcTemplate;

public class PaymentTest {
    public static Timestamp utc(int precision) { return new Timestamp(System.currentTimeMillis()); }
    private final String key="x".repeat(32);
    private final HttpClient http=HttpClient.newHttpClient();
    private URI url;

    private int post(String token,int total,String no,int amount) throws Exception {
        var body="""
            {"orderId":"%s","buyer":11,"total":%d,"refundNo":%s,"refund":%d}
            """.formatted("a".repeat(64),total,no==null?"null":"\""+no+"\"",amount);
        var request=HttpRequest.newBuilder(url).header("X-Payment-Key",token).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return http.send(request,HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test void httpReplayAndRefundLimit() throws Exception {
        try (var ctx=SpringApplication.run(PaymentApplication.class,"--server.port=0","--spring.profiles.active=mock",
                "--PAYMENT_KEY="+key,"--spring.datasource.url=jdbc:h2:mem:pay;MODE=MySQL")) {
            url=URI.create("http://127.0.0.1:"+ctx.getEnvironment().getProperty("local.server.port")+"/internal/mock-wechat");
            var db=ctx.getBean(JdbcTemplate.class);
            db.execute("CREATE ALIAS UTC_TIMESTAMP FOR 'com.starhub.payment.PaymentTest.utc'");
            for (String s:Files.readString(Path.of("../../infra/payment.sql")).split(";"))
                if (s.strip().startsWith("CREATE TABLE")) db.execute(s);
            assertEquals(403,post("invalid",1200,null,0));
            assertEquals(409,post(key,1200,"first",100));
            assertEquals(200,post(key,1200,null,0));
            assertEquals(200,post(key,1200,null,0));
            assertEquals(409,post(key,1201,null,0));
            try (var pool=Executors.newFixedThreadPool(4)) {
                var calls=new java.util.ArrayList<Future<Integer>>();
                for(int i=0;i<8;i++) calls.add(pool.submit(()->post(key,1200,"first",500)));
                for (var call:calls) assertEquals(200,call.get());
            }
            assertEquals(409,post(key,1200,"first",400));
            assertEquals(409,post(key,1200,"second",701));
            assertEquals(200,post(key,1200,"second",700));
            assertEquals(1200,db.queryForObject("SELECT refunded FROM payment_order",Integer.class));
            assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM payment_refund",Integer.class));
        }
    }
}
