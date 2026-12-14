package com.starhub.marketing;

import com.starhub.common.RequestIds;
import feign.RequestInterceptor;
import feign.RequestTemplate;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/** V0.15: calls to other StarHub services (Feign) carry the current request ID. */
@Component
class RequestIdForwarding implements RequestInterceptor {
    @Override
    public void apply(RequestTemplate template) {
        String id = MDC.get(RequestIds.MDC_KEY);
        if (RequestIds.valid(id)) template.header(RequestIds.HEADER, id);
    }
}
