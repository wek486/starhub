package com.starhub.common;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * V0.15 request IDs across services. The gateway issues one UUID per request and forwards it as
 * {@value #HEADER}; every service keeps it (or makes one when called directly), puts it into the
 * logging MDC under {@value #MDC_KEY} and sends it on to the services it calls. Async work carries
 * it in its event (outbox trace_id, claim traceId) and puts it back into the MDC while handling.
 * Only a lower-case UUID is accepted from outside, so a header cannot inject text into the logs.
 */
public final class RequestIds {
    public static final String HEADER = "X-Request-Id";
    public static final String MDC_KEY = "requestId";
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    private RequestIds() {}

    public static boolean valid(String id) {
        return id != null && UUID_TEXT.matcher(id).matches();
    }

    /** The incoming ID when it is a UUID, otherwise a new one. */
    public static String accept(String incoming) {
        return valid(incoming) ? incoming : UUID.randomUUID().toString();
    }
}
