package com.starhub.gateway.ratelimit;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;
import static org.junit.jupiter.api.Assertions.*;

/** V0.24: the routed service learns the client address the limiter resolved; client copies are replaced. */
class ClientIpFilterTest {
    private final ClientIpFilter filter = new ClientIpFilter(new RateLimiter(RateLimiterTest.props("local", List.of()), null));

    private String forwardedFor(String peer, String xff, String claimed) {
        var request = MockServerHttpRequest.get("/api/v1/auth/login").remoteAddress(new InetSocketAddress(peer, 40000));
        if (xff != null) request.header("X-Forwarded-For", xff);
        if (claimed != null) request.header(ClientIpFilter.HEADER, claimed);
        AtomicReference<String> seen = new AtomicReference<>();
        filter.filter(MockServerWebExchange.from(request), exchange -> {
            seen.set(exchange.getRequest().getHeaders().getFirst(ClientIpFilter.HEADER));
            return Mono.empty();
        }).block();
        return seen.get();
    }

    @Test
    void passesTheResolvedClientAndReplacesClaims() {
        assertEquals("203.0.113.9", forwardedFor("127.0.0.1", "203.0.113.9", null), "behind Nginx");
        assertEquals("203.0.113.9", forwardedFor("127.0.0.1", "6.6.6.6, 203.0.113.9", "6.6.6.6"), "client-written parts ignored");
        assertEquals("198.51.100.4", forwardedFor("198.51.100.4", "6.6.6.6", "6.6.6.6"), "untrusted peer is the client");
    }
}
