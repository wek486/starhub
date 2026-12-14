package com.starhub.im;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Boots two real IM instances (all beans, filters, controllers, socket handler, outbox dispatcher and
 * Redis routing) on random loopback ports, sharing one H2 database loaded from infra/im.sql and one
 * throw-away redis-server, with a stub Core serving /internal/im/**. Covers the HTTP surface, one-time
 * tickets, allowed origins, cross-instance delivery, read and delivered frames, and sockets closed by
 * logout. Nothing here can reach the demo database, Redis 16379 or the demo ports.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.MethodName.class)
class ImContextTest {
    private static final String JWT = "im-context-test-jwt-key-0123456789abcdef";
    private static final String INTERNAL = "im-context-test-internal-key-0123456789";
    private static final String ORIGIN = "http://chat.allowed.test";
    private TestDb t;
    private TestRedis r;
    private HttpServer core;
    private ConfigurableApplicationContext a, b;
    private String baseA, baseB;
    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    private ConfigurableApplicationContext boot(int redisPort, String coreUrl) {
        // Command-line arguments outrank application.yml, so nothing falls back to demo resources.
        var app = new SpringApplicationBuilder(ImApplication.class).run(
                "--server.port=0", "--server.address=127.0.0.1", "--spring.main.banner-mode=off",
                "--spring.datasource.url=" + t.url(), "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--spring.data.redis.host=127.0.0.1", "--spring.data.redis.port=" + redisPort,
                "--starhub.core.url=" + coreUrl, "--STARHUB_JWT_KEY=" + JWT, "--STARHUB_INTERNAL_KEY=" + INTERNAL,
                "--starhub.im.allowed-origins=" + ORIGIN, "--starhub.im.listing-cache-ms=0",
                "--starhub.im.auth-timeout-ms=800", "--starhub.im.sweep-ms=300", "--starhub.im.outbox.relay-ms=300");
        var env = app.getEnvironment();
        assertEquals(t.url(), env.getProperty("spring.datasource.url"));
        assertEquals(Integer.toString(redisPort), env.getProperty("spring.data.redis.port"));
        assertNotEquals("8140", env.getProperty("local.server.port"));
        return app;
    }

    @BeforeAll
    void start() throws Exception {
        String exe = TestRedis.executable();
        assumeTrue(exe != null, "redis-server not on PATH");
        t = new TestDb();
        r = new TestRedis(exe);
        int redisPort = r.redis.getConnectionFactory() instanceof org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory f
                ? f.getPort() : 0;
        assertTrue(redisPort > 0 && redisPort != 16379, "throw-away Redis only");
        core = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        core.createContext("/internal/im/", exchange -> {
            String[] parts = exchange.getRequestURI().getPath().split("/");
            long id = Long.parseLong(parts[parts.length - 1]);
            Object data = null;
            if (INTERNAL.equals(exchange.getRequestHeaders().getFirst("X-Internal-Key"))) {
                if (parts[3].equals("listings") && t.listings.containsKey(id)) {
                    var l = t.listings.get(id);
                    data = Map.of("id", Long.toString(l.id()), "campusId", l.campusId(), "sellerId", Long.toString(l.sellerId()),
                            "sellerName", l.sellerName(), "status", l.status(), "title", l.title(), "priceCent", l.priceCent());
                } else if (parts[3].equals("users") && t.users.containsKey(id)) {
                    var u = t.users.get(id);
                    data = Map.of("id", Long.toString(u.id()), "name", u.name(), "campusId", u.campusId());
                }
            }
            int code = data == null ? 404 : 200;
            byte[] body = json.writeValueAsBytes(Map.of("code", code, "message", "x", "data", data == null ? "" : data, "requestId", "core"));
            if (data == null) body = "{\"code\":404,\"message\":\"x\",\"data\":null,\"requestId\":\"core\"}".getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        core.start();
        String coreUrl = "http://127.0.0.1:" + core.getAddress().getPort();
        a = boot(redisPort, coreUrl);
        b = boot(redisPort, coreUrl);
        baseA = "http://127.0.0.1:" + a.getEnvironment().getProperty("local.server.port");
        baseB = "http://127.0.0.1:" + b.getEnvironment().getProperty("local.server.port");
    }

    @AfterAll
    void stop() throws Exception {
        if (a != null) a.close();
        if (b != null) b.close();
        if (core != null) core.stop(0);
        if (r != null) r.close();
        if (t != null) t.close();
    }

    private String sessionOf(long user) {
        String sid = UUID.randomUUID().toString();
        r.redis.opsForHash().put(StudentToken.SESSION_PREFIX + sid, "uid", Long.toString(user));
        return sid;
    }

    private String token(long user, String sid) throws Exception {
        var claims = new JWTClaimsSet.Builder().subject(Long.toString(user)).issuer("starhub-core").audience("student")
                .claim("sid", sid).issueTime(new Date()).expirationTime(Date.from(Instant.now().plusSeconds(600))).build();
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
        jwt.sign(new MACSigner(JWT.getBytes()));
        return jwt.serialize();
    }

    private String token(long user) throws Exception {
        return token(user, sessionOf(user));
    }

    private record Reply(int status, JsonNode body) {
        JsonNode data() {
            return body.path("data");
        }
    }

    private Reply call(String base, String method, String path, String token, String body, boolean client) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(base + path)).method(method,
                body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        if (client) builder.header("X-StarHub-Client", "web");
        if (token != null) builder.header("Authorization", "Bearer " + token);
        var res = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(res.statusCode(), json.readTree(res.body()));
    }

    private Reply get(String base, String path, String token) throws Exception {
        return call(base, "GET", path, token, null, true);
    }

    private Reply post(String base, String path, String token, String body) throws Exception {
        return call(base, "POST", path, token, body, true);
    }

    /** A test socket: frames in a queue, the close code in a future. */
    private final class Socket implements WebSocket.Listener {
        final BlockingQueue<JsonNode> frames = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        private final StringBuilder partial = new StringBuilder();
        WebSocket ws;

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                frames.add(json.readTree(partial.toString()));
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closed.complete(statusCode);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            closed.complete(-1);
        }

        void send(String text) {
            ws.sendText(text, true).join();
        }

        JsonNode next(String type) throws InterruptedException {
            long end = System.currentTimeMillis() + 8000;
            while (System.currentTimeMillis() < end) {
                JsonNode f = frames.poll(200, TimeUnit.MILLISECONDS);
                if (f != null && type.equals(f.path("t").asString())) return f;
            }
            fail("no " + type + " frame");
            return null;
        }
    }

    private Socket connect(String base, String origin) throws Exception {
        var s = new Socket();
        var builder = http.newWebSocketBuilder();
        if (origin != null) builder.header("Origin", origin);
        s.ws = builder.buildAsync(URI.create(base.replace("http", "ws") + "/api/v1/im/ws"), s).get(5, TimeUnit.SECONDS);
        return s;
    }

    private Socket online(String base, String token) throws Exception {
        String ticket = post(base, "/api/v1/im/tickets", token, "{}").data().path("ticket").asString();
        Socket s = connect(base, ORIGIN);
        s.send("{\"t\":\"auth\",\"ticket\":\"" + ticket + "\"}");
        assertNotNull(s.next("ready"));
        return s;
    }

    @Test
    void httpSurface() throws Exception {
        String buyer = token(1), stranger = token(4);
        assertEquals(200, get(baseA, "/api/v1/im/health", null).status());
        assertEquals(401, get(baseA, "/api/v1/conversations", null).status());
        assertEquals(401, call(baseA, "GET", "/api/v1/conversations", null, null, true).status());
        assertEquals(403, call(baseA, "POST", "/api/v1/conversations", buyer, "{\"listingId\":\"101\"}", false).status(),
                "writes need X-StarHub-Client");
        var opened = post(baseA, "/api/v1/conversations", buyer, "{\"listingId\":\"101\"}");
        assertEquals(200, opened.status(), opened.body().toString());
        String c = opened.data().path("id").asString();
        assertEquals("student3", opened.data().path("peer").path("name").asString());
        var self = post(baseA, "/api/v1/conversations", token(3), "{\"listingId\":\"101\"}");
        assertEquals(400, self.status());
        assertEquals("SELF_CONVERSATION", self.data().path("reason").asString());
        assertEquals(404, post(baseA, "/api/v1/conversations", buyer, "{\"listingId\":\"201\"}").status(), "other campus");
        var sent = post(baseB, "/api/v1/conversations/" + c + "/messages", buyer,
                "{\"clientMsgId\":\"ctx-msg-0001\",\"type\":\"TEXT\",\"body\":\"你好\",\"senderId\":\"3\"}");
        assertEquals(200, sent.status(), sent.body().toString());
        assertEquals("1", sent.data().path("message").path("senderId").asString(), "sender comes from the token only");
        var replay = post(baseA, "/api/v1/conversations/" + c + "/messages", buyer,
                "{\"clientMsgId\":\"ctx-msg-0001\",\"type\":\"TEXT\",\"body\":\"你好\"}");
        assertTrue(replay.data().path("replayed").asBoolean());
        var reused = post(baseA, "/api/v1/conversations/" + c + "/messages", buyer,
                "{\"clientMsgId\":\"ctx-msg-0001\",\"type\":\"TEXT\",\"body\":\"换了内容\"}");
        assertEquals(409, reused.status());
        assertEquals("CLIENT_MSG_ID_REUSED", reused.data().path("reason").asString());
        assertEquals(1, get(baseA, "/api/v1/conversations/" + c + "/messages?afterSeq=0", buyer).data().path("items").size());
        assertEquals(404, get(baseA, "/api/v1/conversations/" + c + "/messages?afterSeq=0", stranger).status());
        assertEquals(404, get(baseA, "/api/v1/conversations/" + c, stranger).status());
        assertEquals(404, post(baseA, "/api/v1/conversations/" + c + "/read", stranger, "{\"readSeq\":1}").status());
        assertEquals(0, get(baseA, "/api/v1/conversations", stranger).data().size());
        assertEquals(400, get(baseA, "/api/v1/conversations/" + c + "/messages?afterSeq=x", buyer).status());
        assertEquals(404, get(baseA, "/api/v1/imx", buyer).status());
        assertEquals(1, get(baseA, "/api/v1/im/unread", token(3)).data().path("total").asLong());
        assertEquals(1, get(baseA, "/api/v1/conversations/" + c, buyer).data().path("lastSeq").asLong());
    }

    @Test
    void realtimeAcrossInstances() throws Exception {
        String buyer = token(1), seller = token(3), stranger = token(4);
        String c = post(baseA, "/api/v1/conversations", buyer, "{\"listingId\":\"102\"}").data().path("id").asString();
        Socket buyerOnA = online(baseA, buyer);
        Socket sellerOnB = online(baseB, seller);
        Socket strangerOnB = online(baseB, stranger);
        String nodeA = a.getBean(Router.class).nodeId, nodeB = b.getBean(Router.class).nodeId;
        assertNotEquals(nodeA, nodeB);

        post(baseA, "/api/v1/conversations/" + c + "/messages", buyer, "{\"clientMsgId\":\"x-inst-0001\",\"type\":\"TEXT\",\"body\":\"A 到 B\"}");
        JsonNode atSeller = sellerOnB.next("msg");
        assertEquals(c, atSeller.path("c").asString());
        assertEquals("A 到 B", atSeller.path("m").path("text").asString());
        assertEquals(1, atSeller.path("m").path("seq").asLong());
        assertEquals("x-inst-0001", buyerOnA.next("msg").path("m").path("clientMsgId").asString(), "the sender's own devices get it too");

        post(baseB, "/api/v1/conversations/" + c + "/messages", seller,
                "{\"clientMsgId\":\"x-inst-0002\",\"type\":\"LISTING_CARD\",\"body\":{\"listingId\":\"101\"}}");
        JsonNode atBuyer = buyerOnA.next("msg");
        assertEquals("LISTING_CARD", atBuyer.path("m").path("type").asString());
        assertEquals("银色头戴式降噪耳机", atBuyer.path("m").path("card").path("title").asString());
        sellerOnB.next("msg");

        buyerOnA.send("{\"t\":\"delivered\",\"c\":\"" + c + "\",\"seq\":2}");
        assertEquals(2, sellerOnB.next("delivered").path("seq").asLong());
        post(baseA, "/api/v1/conversations/" + c + "/read", buyer, "{\"readSeq\":2}");
        JsonNode read = sellerOnB.next("read");
        assertEquals("1", read.path("u").asString());
        assertEquals(2, read.path("readSeq").asLong());

        sellerOnB.send("{\"t\":\"sync\"}");
        JsonNode sync = sellerOnB.next("sync");
        boolean found = false;
        for (JsonNode item : sync.path("items")) if (item.path("c").asString().equals(c)) {
            found = true;
            assertEquals(2, item.path("lastSeq").asLong());
            assertEquals(2, item.path("peerReadSeq").asLong());
        }
        assertTrue(found);
        sellerOnB.send("{\"t\":\"ping\"}");
        assertFalse(sellerOnB.next("pong").path("v").asString().isEmpty());

        // The stranger guessed the id: a forged "delivered" frame is dropped, and no event ever reaches it.
        strangerOnB.send("{\"t\":\"delivered\",\"c\":\"" + c + "\",\"seq\":1}");
        Thread.sleep(1000);
        assertTrue(strangerOnB.frames.stream().noneMatch(f -> c.equals(f.path("c").asString())), strangerOnB.frames.toString());
        assertTrue(buyerOnA.frames.stream().noneMatch(f -> "delivered".equals(f.path("t").asString())));
        for (Socket s : List.of(buyerOnA, sellerOnB, strangerOnB)) s.ws.abort();
    }

    @Test
    void ticketsAndOrigins() throws Exception {
        String buyer = token(1);
        String ticket = post(baseA, "/api/v1/im/tickets", buyer, "{}").data().path("ticket").asString();
        assertEquals(43, ticket.length());
        Socket first = connect(baseA, ORIGIN);
        first.send("{\"t\":\"auth\",\"ticket\":\"" + ticket + "\"}");
        first.next("ready");
        Socket replayed = connect(baseB, ORIGIN);
        replayed.send("{\"t\":\"auth\",\"ticket\":\"" + ticket + "\"}");
        assertEquals(4401, replayed.closed.get(5, TimeUnit.SECONDS), "a ticket works once, on any instance");
        Socket forged = connect(baseA, ORIGIN);
        forged.send("{\"t\":\"auth\",\"ticket\":\"" + "A".repeat(43) + "\"}");
        assertEquals(4401, forged.closed.get(5, TimeUnit.SECONDS));
        Socket silent = connect(baseA, ORIGIN);
        assertEquals(4408, silent.closed.get(5, TimeUnit.SECONDS), "no auth frame in time");
        var evil = assertThrows(ExecutionException.class, () -> connect(baseA, "http://evil.test"));
        assertInstanceOf(WebSocketHandshakeException.class, evil.getCause());
        assertEquals(403, ((WebSocketHandshakeException) evil.getCause()).getResponse().statusCode());
        assertEquals(401, post(baseA, "/api/v1/im/tickets", "not-a-token", "{}").status());
        first.ws.abort();
    }

    @Test
    void logoutAndDeviceRemovalCloseTheSocket() throws Exception {
        String sid = sessionOf(4), other = sessionOf(4);
        String token = token(4, sid), otherToken = token(4, other);
        Socket phone = online(baseA, token);
        Socket laptop = online(baseB, otherToken);
        r.redis.delete(StudentToken.SESSION_PREFIX + sid);   // what Core does on logout / device removal
        assertEquals(4401, phone.closed.get(5, TimeUnit.SECONDS));
        assertFalse(laptop.closed.isDone(), "the other device stays online");
        assertEquals(401, post(baseA, "/api/v1/im/tickets", token, "{}").status(), "no new ticket for the ended session");
        laptop.send("{\"t\":\"ping\"}");
        assertNotNull(laptop.next("pong"));
        laptop.ws.abort();
    }

    @Test
    void repeatedRedisCheckFailuresRequireReauthentication() throws Exception {
        String sid = sessionOf(1);
        Socket socket = online(baseA, token(1, sid));
        // Force a pipeline WRONGTYPE error only on this test's disposable Redis.
        String key = StudentToken.SESSION_PREFIX + sid;
        try {
            r.redis.opsForValue().set(key, "broken");
            assertEquals(1011, socket.closed.get(5, TimeUnit.SECONDS));
        } finally {
            r.redis.delete(key);
            socket.ws.abort();
        }
    }

    @Test
    void uploadsAcrossNodesRequireBindingAndMembershipForRangeDownload() throws Exception {
        String buyer = token(1), seller = token(3), stranger = token(4);
        String c = post(baseA,"/api/v1/conversations",buyer,"{\"listingId\":\"101\"}").data().path("id").asString();
        String text = "a".repeat(ChatFiles.PART - 1) + "你好";
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String init = """
                {"conversationId":"%s","name":"课件.txt","sha256":"%s","size":%d}
                """.formatted(c,Chats.sha256(text),bytes.length);
        String root = "/api/v1/im/files";
        assertEquals(404,post(baseA,root,stranger,init).status());
        assertEquals(400,post(baseA,root,buyer,init.replace("课件","../x")).status());
        var opened = post(baseA,root,buyer,init);
        assertEquals(200,opened.status(),opened.body().toString());
        String id = opened.data().path("uploadId").asString();
        String path = root + "/" + id;
        assertEquals(404,get(baseB,path,seller).status());
        assertEquals(409,post(baseB,path + "/complete",buyer,"{}").status());
        for (int index : new int[] {1,1,0}) {
            int from = index * ChatFiles.PART;
            var chunk = HttpRequest.newBuilder(URI.create((index == 0 ? baseA : baseB) + path + "/parts/" + index))
                    .header("Content-Type","application/octet-stream").header("Authorization","Bearer " + buyer)
                    .header("X-StarHub-Client","web")
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes,from,Math.min(bytes.length-from,ChatFiles.PART)));
            var reply = http.send(chunk.build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(200,reply.statusCode(),reply.body());
        }
        assertEquals(2,get(baseA,path,buyer).data().path("parts").size());
        assertEquals("READY",post(baseB,path+"/complete",buyer,"{}").data().path("state").asString());
        assertEquals(404,get(baseA,path+"/download",seller).status());
        String send = """
                {"type":"FILE","body":{"uploadId":"%s"},"clientMsgId":"file-test-01"}
                """.formatted(id);
        String messages = "/api/v1/conversations/" + c + "/messages";
        assertEquals(404,post(baseB,messages,seller,send).status());
        var sent = post(baseB,messages,buyer,send);
        assertEquals(id,sent.data().path("message").path("file").path("id").asString(),sent.body().toString());
        assertTrue(post(baseA,messages,buyer,send).data().path("replayed").asBoolean());
        assertEquals(409,post(baseA,messages,buyer,send.replace("-01","-02")).status());
        assertEquals(404,get(baseA,path+"/download",stranger).status());
        var range = HttpRequest.newBuilder(URI.create(baseA + path + "/download"))
                .header("Authorization","Bearer " + seller).header("Range","bytes=" + (ChatFiles.PART - 1) + "-");
        var reply = http.send(range.build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(206,reply.statusCode());
        assertEquals("你好",reply.body());
        assertEquals(416,http.send(range.setHeader("Range","bytes=99999999-").build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
    }

    @Test
    void pendingOutboxRowsArePublishedByTheRelay() throws Exception {
        String buyer = token(1), seller = token(3);
        String c = post(baseA, "/api/v1/conversations", buyer, "{\"listingId\":\"101\"}").data().path("id").asString();
        Socket sellerOnB = online(baseB, seller);
        // A row committed by an instance that died before publishing: only the relay can send it.
        var sent = post(baseA, "/api/v1/conversations/" + c + "/messages", buyer,
                "{\"clientMsgId\":\"relay-" + UUID.randomUUID() + "\",\"type\":\"TEXT\",\"body\":\"relay\"}");
        long seq = sent.data().path("message").path("seq").asLong();
        while (true) {
            JsonNode f = sellerOnB.next("msg");
            if (f.path("m").path("seq").asLong() == seq) break;
        }
        t.db.update("UPDATE outbox SET state = 'PENDING', next_attempt_at = ? WHERE type = 'MESSAGE' AND ref_id = ?",
                Chats.db(Instant.now().minusSeconds(1)), Long.parseLong(sent.data().path("message").path("id").asString()));
        JsonNode again = sellerOnB.next("msg");
        assertEquals(seq, again.path("m").path("seq").asLong(), "re-published (clients drop it as a duplicate)");
        // The relay marks the row SENT only after the push went out: wait for that commit.
        long pending = -1;
        for (int i = 0; i < 50 && pending != 0; i++) {
            pending = t.count("SELECT COUNT(*) FROM outbox WHERE state = 'PENDING' AND type = 'MESSAGE'");
            if (pending != 0) Thread.sleep(100);
        }
        assertEquals(0, pending);
        sellerOnB.ws.abort();
    }
}
