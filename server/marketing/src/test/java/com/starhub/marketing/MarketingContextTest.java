package com.starhub.marketing;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.*;
import java.net.URI;
import java.net.http.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Boots the real marketing application (all beans, filters, controllers, error handling) on a random
 * loopback port against H2 loaded from infra/marketing.sql and a throw-away redis-server, with
 * RabbitMQ off. Exercises the V0.8 HTTP surface: merchant permission, preview, redeem with
 * Idempotency-Key replay and conflicts, masked student lists, owner-only code reveal and the internal
 * reconciliation, preflight, anomaly and operation-log endpoints. Core is not called on these paths.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MarketingContextTest {
    private static final String JWT = "context-test-jwt-key-0123456789abcdef";
    private static final String INTERNAL = "context-test-internal-key-0123456789ab";
    private TestDb t;
    private com.sun.net.httpserver.HttpServer profiles;
    private TestRedis r;
    private ConfigurableApplicationContext app;
    private String base;
    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();
    private static final String CODE = "HJKLMNPQ2345";

    @BeforeAll
    void boot() throws Exception {
        String exe = TestRedis.executable();
        assumeTrue(exe != null, "redis-server not on PATH");
        t = new TestDb();
        DiningTest.migrate(t);
        profiles = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        profiles.createContext("/api/v1/me", exchange -> {
            byte[] body = """
                {"code":200,"message":"OK","data":{"id":"11","username":"test","campusId":1,"campusName":"test"},"requestId":"test"}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type","application/json");
            exchange.sendResponseHeaders(200,body.length);
            try (var stream=exchange.getResponseBody()) { stream.write(body); }
        });
        profiles.start();
        r = new TestRedis(exe);
        Instant now = Instant.now();
        t.campaign(9300, 1, 10, 9, now.minusSeconds(60), now.plusSeconds(3600), now.plusSeconds(86400));
        t.voucher(9301, 9300, 1, CODE, now.plusSeconds(86400));
        int redisPort = r.redis.getConnectionFactory() instanceof org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory f
                ? f.getPort() : 0;
        assertTrue(redisPort > 0 && redisPort != 16379, "throw-away Redis only");
        // Command-line arguments: they outrank application.yml (builder.properties() would not), so
        // nothing here can fall back to the demo ports, database, Redis or RabbitMQ.
        app = new SpringApplicationBuilder(MarketingApplication.class).run(
                "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                "--spring.datasource.url=" + t.url(), "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.data.redis.host=127.0.0.1", "--spring.data.redis.port=" + redisPort,
                "--spring.rabbitmq.port=1", "--starhub.marketing.async.enabled=false",
                "--starhub.marketing.lifecycle.enabled=false", "--starhub.marketing.reconcile.enabled=false",
                "--starhub.marketing.worker.enabled=false", "--starhub.marketing.relay.enabled=false",
                "--starhub.dining.enabled=true", "--starhub.core.url=http://127.0.0.1:"+profiles.getAddress().getPort(),
                "--STARHUB_JWT_KEY=" + JWT, "--STARHUB_INTERNAL_KEY=" + INTERNAL);
        var env = app.getEnvironment();
        assertEquals(t.url(), env.getProperty("spring.datasource.url"), "must run on the test database only");
        assertEquals(Integer.toString(redisPort), env.getProperty("spring.data.redis.port"));
        assertNotEquals("8130", env.getProperty("local.server.port"));
        base = "http://127.0.0.1:" + app.getEnvironment().getProperty("local.server.port");
    }

    @AfterAll
    void shutdown() throws Exception {
        if (profiles != null) profiles.stop(0);
        if (app != null) app.close();
        if (r != null) r.close();
        if (t != null) t.close();
    }

    private String token(long user) throws Exception {
        String sid = UUID.randomUUID().toString();
        r.redis.opsForHash().put("starhub:v2:sid:" + sid, "uid", Long.toString(user));
        var claims = new JWTClaimsSet.Builder().subject(Long.toString(user)).issuer("starhub-core").audience("student")
                .claim("sid", sid).issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(600))).build();
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(JWT.getBytes()));
        return jwt.serialize();
    }

    private record Reply(int status, JsonNode body, HttpHeaders headers) {}

    @Test
    void diningOverHttp() throws Exception {
        String path="/api/v1/marketing/dining", student=token(11);
        assertEquals(401,send("GET",path,null,null,Map.of()).status());
        t.db.update("INSERT INTO shop_member(shop_id,user_id,role,created_at,updated_at) VALUES(1,11,'MANAGER',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))");
        var multipart=new java.io.ByteArrayOutputStream();
        var fields=Map.of("shop","1","title","meal","kind","FOOD","stock","2","cents","1200","pickup","gate","delivery","true");
        for (var f:fields.entrySet()) multipart.write(("--test\r\nContent-Disposition: form-data; name=\""+
                f.getKey()+"\"\r\n\r\n"+f.getValue()+"\r\n").getBytes());
        multipart.write("--test\r\nContent-Disposition: form-data; name=\"file\"; filename=\"meal.png\"\r\nContent-Type: image/png\r\n\r\n".getBytes());
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(80,60,1),"png",multipart);
        multipart.write("\r\n--test--\r\n".getBytes());
        var post=HttpRequest.newBuilder(URI.create(base+path+"/items"))
                .header("X-StarHub-Client","web")
                .header("Authorization","Bearer "+student).header("Idempotency-Key","upload-123")
                .header("Content-Type","multipart/form-data; boundary=test")
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipart.toByteArray())).build();
        var uploaded=http.send(post,HttpResponse.BodyHandlers.ofString());
        assertEquals(200,uploaded.statusCode(),uploaded.body());
        assertEquals(200,http.send(post,HttpResponse.BodyHandlers.ofString()).statusCode());
        t.db.update("UPDATE shop_member SET state='DISABLED' WHERE user_id=11");
        var enabled=send("POST","/internal/marketing/dining-shops/1/true",null,"{}",
                Map.of("X-Internal-Key",INTERNAL,"X-Operator-Id","1"));
        assertEquals(200,enabled.status(),enabled.body().toString());
        var home=send("GET",path,student,null,Map.of());
        assertEquals(200,home.status(),home.body().toString());
        assertEquals(1,home.body().path("data").path("items").size());
        var image=http.send(HttpRequest.newBuilder(URI.create(base+path+"/items/1/photo"))
                .header("Authorization","Bearer "+student).build(),HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200,image.statusCode());
        assertEquals(80,javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(image.body())).getWidth());
        var response=send("POST",path+"/orders?user=3&campus=2",student,"""
                {"shop":"1","items":{"1":1},"destination":"","voucher":null,"expected":1200}
                """,Map.of("Idempotency-Key","request-123"));
        assertEquals(200,response.status(),response.body().toString());
        assertEquals(11,t.count("SELECT buyer FROM dining_order"));
    }

    private Reply send(String method, String path, String token, String body, Map<String, String> headers) throws Exception {
        var b = HttpRequest.newBuilder(URI.create(base + path)).method(method,
                body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json").header("X-StarHub-Client", "web");
        if (token != null) b.header("Authorization", "Bearer " + token);
        headers.forEach(b::header);
        var res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(res.statusCode(), json.readTree(res.body()), res.headers());
    }

    private Reply redeem(String token, String code, String key) throws Exception {
        return send("POST", "/api/v1/merchant/vouchers/redeem", token, "{\"shopId\":1,\"code\":\"" + code + "\"}",
                key == null ? Map.of() : Map.of("Idempotency-Key", key));
    }

    @Test
    void merchantRedemptionOverHttp() throws Exception {
        String staff = token(3), student = token(1), otherStaff = token(2);
        assertEquals(401, send("GET", "/api/v1/merchant/me", null, null, Map.of()).status());
        assertEquals(403, send("GET", "/api/v1/merchant/me", student, null, Map.of()).status());
        var me = send("GET", "/api/v1/merchant/me", staff, null, Map.of());
        assertEquals(200, me.status());
        assertEquals("湖畔咖啡", me.body().path("data").path("shops").get(0).path("shopName").asString());

        var list = send("GET", "/api/v1/marketing/me/vouchers", student, null, Map.of());
        assertEquals("HJ••••••••45", list.body().path("data").get(0).path("code").asString());
        assertFalse(list.body().toString().contains(CODE), "lists never carry the usable code");
        assertEquals(CODE, send("GET", "/api/v1/marketing/me/vouchers/9301/code", student, null, Map.of())
                .body().path("data").path("code").asString());
        assertEquals(404, send("GET", "/api/v1/marketing/me/vouchers/9301/code", staff, null, Map.of()).status());

        var preview = send("POST", "/api/v1/merchant/vouchers/preview", staff, "{\"shopId\":1,\"code\":\"hjkl-mnpq-2345\"}", Map.of());
        assertEquals("AVAILABLE", preview.body().path("data").path("status").asString());
        assertEquals(403, send("POST", "/api/v1/merchant/vouchers/preview", otherStaff, "{\"shopId\":1,\"code\":\"" + CODE + "\"}",
                Map.of()).status());

        assertEquals(400, redeem(staff, CODE, null).status());
        var ok = redeem(staff, CODE, "ctx-redeem-0001");
        assertEquals(200, ok.status(), ok.body().toString());
        assertEquals("HJ••••••••45", ok.body().path("data").path("code").asString());
        var replay = redeem(staff, CODE, "ctx-redeem-0001");
        assertEquals(200, replay.status());
        assertTrue(replay.body().path("data").path("replayed").asBoolean());
        assertEquals(ok.body().path("data").path("redemptionId").asString(), replay.body().path("data").path("redemptionId").asString());
        var twice = redeem(staff, CODE, "ctx-redeem-0002");
        assertEquals(409, twice.status());
        assertEquals("ALREADY_REDEEMED", twice.body().path("data").path("reason").asString());
        assertEquals(409, twice.body().path("code").asInt(), "unified envelope");
        assertNotNull(twice.body().path("requestId").asString());
        var reused = redeem(staff, "ZZZZZZZZZZZZ", "ctx-redeem-0001");
        assertEquals("KEY_REUSED", reused.body().path("data").path("reason").asString());
        assertEquals(409, send("GET", "/api/v1/marketing/me/vouchers/9301/code", student, null, Map.of()).status());
        var history = send("GET", "/api/v1/merchant/redemptions?shopId=1", staff, null, Map.of());
        assertEquals(1, history.body().path("data").size());
        assertEquals(1, t.count("SELECT COUNT(*) FROM voucher_redemption"));
    }

    @Test
    void internalOperationsNeedTheInternalKeyAndAReason() throws Exception {
        Map<String, String> admin = Map.of("X-Internal-Key", INTERNAL, "X-Operator-Id", "1");
        assertEquals(403, send("GET", "/internal/marketing/campaigns/9300/preflight?op=rebuild", null, null, Map.of()).status());
        var preflight = send("GET", "/internal/marketing/campaigns/9300/preflight?op=rebuild", null, null, admin);
        assertEquals(200, preflight.status(), preflight.body().toString());
        assertFalse(preflight.body().path("data").path("allowed").asBoolean(), "RabbitMQ statistics unavailable: blocked");
        var run = send("POST", "/internal/marketing/campaigns/9300/reconcile", null, null, admin);
        assertEquals(200, run.status(), run.body().toString());
        assertTrue(run.body().path("data").path("problems").toString().contains("REDIS_KEYS_MISSING"));
        assertEquals(1, send("GET", "/internal/marketing/campaigns/9300/reconcile/runs", null, null, admin)
                .body().path("data").size());
        assertEquals(200, send("GET", "/internal/marketing/campaigns/9300/anomalies", null, null, admin).status());
        assertEquals(400, send("POST", "/internal/marketing/campaigns/9300/rebuild", null, "{}", admin).status(),
                "a reason is required");
        assertEquals(400, send("POST", "/internal/marketing/anomalies/act", null,
                "{\"requestId\":\"9300.0123456789abcdef0123456789abcdef\",\"action\":\"RETRY\",\"reason\":\"\"}", admin).status());
        assertEquals(200, send("GET", "/internal/marketing/ops?campaignId=9300", null, null, admin).status());
        assertEquals(404, send("GET", "/api/v1/merchantx", null, null, Map.of()).status());
    }
}
