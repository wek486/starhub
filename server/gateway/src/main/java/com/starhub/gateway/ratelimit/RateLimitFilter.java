package com.starhub.gateway.ratelimit;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Applies {@link RateLimiter} before any route runs. Refusals use the platform error envelope
 * {code, message, data, requestId}: 429 with Retry-After (whole seconds, rounded up) and
 * data.reason=RATE_LIMITED, or 503 RATE_LIMIT_UNAVAILABLE in fail-closed mode while Redis is down.
 * The client keeps its Idempotency-Key when it retries after Retry-After.
 */
public class RateLimitFilter implements GlobalFilter, Ordered {
    private final RateLimiter limiter;

    public RateLimitFilter(RateLimiter limiter) {
        this.limiter = limiter;
    }

    @Override
    public int getOrder() {
        return -200;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!limiter.enabled()) return chain.filter(exchange);
        var request = exchange.getRequest();
        return limiter.buckets(request.getMethod().name(), request.getPath().pathWithinApplication().value(),
                        request.getRemoteAddress(), request.getHeaders().get("X-Forwarded-For"),
                        request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION))
                .flatMap(limiter::decide)
                .flatMap(decision -> {
                    if (decision.allowed()) {
                        if (decision.degraded()) exchange.getResponse().getHeaders().set("X-RateLimit-Mode", "degraded");
                        return chain.filter(exchange);
                    }
                    return refuse(exchange, decision);
                });
    }

    static String body(RateLimiter.Decision decision, String requestId) {
        if (decision.unavailable())
            return "{\"code\":503,\"message\":\"限流服务暂时不可用，请稍后重试\",\"data\":{\"reason\":\"RATE_LIMIT_UNAVAILABLE\"},"
                    + "\"requestId\":\"" + requestId + "\"}";
        return "{\"code\":429,\"message\":\"请求过于频繁，请稍后重试\",\"data\":{\"reason\":\"RATE_LIMITED\",\"rule\":\""
                + decision.ruleId() + "\",\"retryAfterMs\":" + decision.retryAfterMs() + "},\"requestId\":\"" + requestId + "\"}";
    }

    static long retryAfterSeconds(long ms) {
        return Math.max(1, (ms + 999) / 1000);
    }

    private Mono<Void> refuse(ServerWebExchange exchange, RateLimiter.Decision decision) {
        ServerHttpResponse response = exchange.getResponse();
        // The ID issued by RequestIdFilter, so the 429 and the gateway access line match.
        String requestId = exchange.getAttributeOrDefault(com.starhub.gateway.RequestIdFilter.ATTRIBUTE, UUID.randomUUID().toString());
        response.setStatusCode(decision.unavailable() ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.TOO_MANY_REQUESTS);
        HttpHeaders headers = response.getHeaders();
        headers.setContentType(new MediaType("application", "json", StandardCharsets.UTF_8));
        headers.set("Retry-After", Long.toString(retryAfterSeconds(decision.retryAfterMs())));
        headers.set("X-Request-Id", requestId);
        headers.setCacheControl("no-store");
        byte[] bytes = body(decision, requestId).getBytes(StandardCharsets.UTF_8);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
    }
}
