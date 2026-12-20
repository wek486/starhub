package com.starhub.gateway.ratelimit;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * V0.24: tells the routed service the client address, as the rate limiter resolves it (X-Forwarded-For
 * read only from trusted proxies, right-most untrusted hop). Spring Cloud Gateway drops untrusted
 * X-Forwarded-For entries on the way out, so Core's sign-in history would otherwise only ever see the
 * gateway. A value sent by the client itself is always replaced.
 */
public class ClientIpFilter implements GlobalFilter, Ordered {
    public static final String HEADER = "X-StarHub-Client-IP";
    private final RateLimiter limiter;

    public ClientIpFilter(RateLimiter limiter) {
        this.limiter = limiter;
    }

    @Override
    public int getOrder() {
        return -300;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        var request = exchange.getRequest();
        String ip = limiter.clientIp(request.getRemoteAddress(), request.getHeaders().get("X-Forwarded-For"));
        var forwarded = request.mutate().headers(h -> {
            h.remove(HEADER);
            if (!"unknown".equals(ip)) h.set(HEADER, ip);
        }).build();
        return chain.filter(exchange.mutate().request(forwarded).build());
    }
}
