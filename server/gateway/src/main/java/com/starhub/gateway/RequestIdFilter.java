package com.starhub.gateway;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * V0.15: the edge issues one request ID per request (a client-supplied X-Request-Id is replaced),
 * forwards it to the routed service and returns it to the client. One access line per request:
 * requestId, method, path, status, duration and route. Runs before rate limiting, so a 429 carries
 * the same ID. Query strings are never logged (they can hold search text or cursors).
 */
@Component
public class RequestIdFilter implements GlobalFilter, Ordered {
    public static final String HEADER = "X-Request-Id";
    public static final String ATTRIBUTE = "starhub.requestId";
    private static final Logger log = LoggerFactory.getLogger(RequestIdFilter.class);

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String id = UUID.randomUUID().toString();
        long started = System.nanoTime();
        exchange.getAttributes().put(ATTRIBUTE, id);
        var request = exchange.getRequest().mutate().headers(h -> h.set(HEADER, id)).build();
        var forwarded = exchange.mutate().request(request).build();
        forwarded.getResponse().beforeCommit(() -> {
            forwarded.getResponse().getHeaders().set(HEADER, id);
            return Mono.empty();
        });
        return chain.filter(forwarded).doFinally(signal -> {
            Route route = forwarded.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
            var status = forwarded.getResponse().getStatusCode();
            log.info("requestId={} {} {} status={} {}ms route={}", id, request.getMethod().name(),
                    request.getPath().pathWithinApplication().value(), status == null ? "-" : status.value(),
                    (System.nanoTime() - started) / 1_000_000, route == null ? "-" : route.getId());
        });
    }
}
