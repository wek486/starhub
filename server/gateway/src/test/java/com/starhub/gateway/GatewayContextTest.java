package com.starhub.gateway;

import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Boots the real gateway on a random loopback port with a throw-away redis-server and a stub
 * upstream standing in for marketing and Core: the merchant route, stripped identity headers and the
 * configured redeem limits (redeem-user 10 + 5/s by default) answering 429 with Retry-After.
 * V0.9: a Reactor Netty upstream stands in for the IM service: its HTTP route, the WebSocket upgrade
 * through the same http:// route (Origin forwarded, frames both ways) and the stripped identity headers.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GatewayContextTest {
    private Process redis;
    private HttpServer upstream;
    private reactor.netty.DisposableServer im;
    private final List<String> imSeen = new CopyOnWriteArrayList<>();
    private ConfigurableApplicationContext app;
    private String base;
    private final List<String> seen = new CopyOnWriteArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    private static int freePort() throws Exception {
        try (var s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static String redisServer() {
        for (String dir : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator))
            for (String n : List.of("redis-server.exe", "redis-server")) {
                File f = new File(dir, n);
                if (f.isFile() && f.canExecute()) return f.getAbsolutePath();
            }
        return null;
    }

    @BeforeAll
    void boot() throws Exception {
        String exe = redisServer();
        assumeTrue(exe != null, "redis-server not on PATH");
        int redisPort = freePort();
        redis = new ProcessBuilder(exe, "--port", Integer.toString(redisPort), "--bind", "127.0.0.1", "--save", "",
                "--appendonly", "no").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            seen.add(exchange.getRequestURI().getPath() + "|" + exchange.getRequestHeaders().getFirst("X-User-Id"));
            byte[] body = "{\"code\":200,\"message\":\"OK\",\"data\":null,\"requestId\":\"up\"}".getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
        String stub = "http://127.0.0.1:" + upstream.getAddress().getPort();
        im = reactor.netty.http.server.HttpServer.create().host("127.0.0.1").port(0)
                .route(routes -> routes
                        .ws("/api/v1/im/ws", (in, out) -> {
                            imSeen.add("ws|" + in.headers().get("Origin") + "|" + in.headers().get("X-User-Id"));
                            return out.sendString(reactor.core.publisher.Flux.just("hello")
                                    .concatWith(in.receive().asString().map(text -> "echo:" + text)));
                        })
                        .put("/api/v1/im/files/abc/parts/0", (req,res) -> res.send(req.receive().retain()))
                        .get("/api/v1/im/files/abc/download", (req,res) -> res.status(206)
                                .header("Content-Range","bytes 1-2/3")
                                .sendString(reactor.core.publisher.Mono.just(req.requestHeaders().get("Range"))))
                        .get("/api/v1/im/health", (req, res) -> {
                            imSeen.add("http|" + req.requestHeaders().get("X-User-Id"));
                            return res.header("Content-Type", "application/json")
                                    .sendString(reactor.core.publisher.Mono.just("{\"code\":200,\"message\":\"OK\",\"data\":{\"service\":\"stub-im\"},\"requestId\":\"im\"}"));
                        }))
                .bindNow();
        Thread.sleep(300);
        app = new SpringApplicationBuilder(GatewayApplication.class).run("--server.port=0", "--server.address=127.0.0.1",
                "--spring.main.banner-mode=off", "--spring.data.redis.host=127.0.0.1",
                "--spring.data.redis.port=" + redisPort, "--marketing.uri=" + stub, "--core.uri=" + stub,
                "--im.uri=http://127.0.0.1:" + im.port());
        assertEquals(Integer.toString(redisPort), app.getEnvironment().getProperty("spring.data.redis.port"));
        base = "http://127.0.0.1:" + app.getEnvironment().getProperty("local.server.port");
    }

    @AfterAll
    void shutdown() {
        if (app != null) app.close();
        if (upstream != null) upstream.stop(0);
        if (im != null) im.disposeNow();
        if (redis != null) redis.destroyForcibly();
    }

    private HttpResponse<String> post(String path, String forwardedFor) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).POST(HttpRequest.BodyPublishers.ofString("{}"))
                .header("Content-Type", "application/json").header("X-User-Id", "999")
                .header("X-Forwarded-For", forwardedFor).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void merchantRouteIsLimitedAndForgedIdentityHeadersAreRemoved() throws Exception {
        int ok = 0;
        HttpResponse<String> limited = null;
        for (int i = 0; i < 40 && limited == null; i++) {
            var res = post("/api/v1/merchant/vouchers/redeem", "198.51.100.77");
            if (res.statusCode() == 200) ok++;
            else limited = res;
        }
        assertNotNull(limited, "the redeem limit must trigger");
        assertEquals(429, limited.statusCode());
        assertTrue(ok >= 10 && ok < 20, "about the configured burst before 429, got " + ok);
        assertTrue(Integer.parseInt(limited.headers().firstValue("Retry-After").orElseThrow()) >= 1);
        assertTrue(limited.body().contains("\"code\":429") && limited.body().contains("RATE_LIMITED"));
        assertTrue(seen.stream().anyMatch(s -> s.startsWith("/api/v1/merchant/vouchers/redeem|")));
        assertTrue(seen.stream().allMatch(s -> s.endsWith("|null")), "X-User-Id never reaches the service: " + seen);
        assertEquals(200, post("/api/v1/merchant/vouchers/redeem", "198.51.100.78").statusCode(),
                "another client address has its own budget");
        assertEquals(200, post("/api/v1/listings", "198.51.100.77").statusCode(), "other routes are not limited");
    }

    @Test
    void imFileTransferKeepsFullChunkAndRangeHeaders() throws Exception {
        String prefix = base + "/api/v1/im/files/abc";
        byte[] bytes = new byte[1024 * 1024];
        new Random(1).nextBytes(bytes);
        var reply = http.send(HttpRequest.newBuilder(URI.create(prefix + "/parts/0"))
                .header("Content-Type","application/octet-stream").PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, reply.statusCode());
        assertArrayEquals(bytes, reply.body());
        var range = http.send(HttpRequest.newBuilder(URI.create(prefix + "/download"))
                .header("Range","bytes=1-2").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(206, range.statusCode());
        assertEquals("bytes 1-2/3", range.headers().firstValue("Content-Range").orElseThrow());
        assertEquals("bytes=1-2", range.body());
    }

    @Test
    void imRouteCarriesHttpAndWebSocketUpgrades() throws Exception {
        var health = http.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/im/health")).header("X-User-Id", "999").build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, health.statusCode());
        assertTrue(health.body().contains("stub-im"), "routed to the IM service, not the Core catch-all");
        var frames = new java.util.concurrent.LinkedBlockingQueue<String>();
        var socket = http.newWebSocketBuilder().header("Origin", "http://127.0.0.1:5173").header("X-User-Id", "999")
                .buildAsync(URI.create(base.replace("http", "ws") + "/api/v1/im/ws"), new java.net.http.WebSocket.Listener() {
                    @Override
                    public java.util.concurrent.CompletionStage<?> onText(java.net.http.WebSocket ws, CharSequence data, boolean last) {
                        frames.add(data.toString());
                        ws.request(1);
                        return null;
                    }
                }).get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals("hello", frames.poll(10, java.util.concurrent.TimeUnit.SECONDS));
        socket.sendText("{\"t\":\"ping\"}", true).join();
        assertEquals("echo:{\"t\":\"ping\"}", frames.poll(10, java.util.concurrent.TimeUnit.SECONDS));
        socket.abort();
        var foreign = assertThrows(java.util.concurrent.ExecutionException.class, () -> http.newWebSocketBuilder()
                .header("Origin", "http://evil.test").buildAsync(URI.create(base.replace("http", "ws") + "/api/v1/im/ws"),
                        new java.net.http.WebSocket.Listener() {}).get(10, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(403, ((java.net.http.WebSocketHandshakeException) foreign.getCause()).getResponse().statusCode(),
                "a page on another site cannot open the chat socket");
        assertTrue(imSeen.contains("ws|http://127.0.0.1:5173|null"), "Origin reaches the IM service, X-User-Id does not: " + imSeen);
        assertTrue(imSeen.contains("http|null"), imSeen.toString());
    }
}
