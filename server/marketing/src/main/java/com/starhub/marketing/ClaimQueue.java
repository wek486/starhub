package com.starhub.marketing;

import com.starhub.common.EventPublisher;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * RabbitMQ side of the claim pipeline: durable exchange starhub.events, routing key ClaimAccepted,
 * durable queue starhub.marketing.claims (+ .invalid for malformed events, declared by the inbox).
 * <p>
 * V0.8: {@link #stats()} also reports unacknowledged messages when the RabbitMQ management API is
 * configured ({@code starhub.marketing.rabbit.management-url}); AMQP itself only exposes the ready
 * count. Without it, unacked work is tracked through the ClaimWorker markers in Redis.
 */
@Component
public class ClaimQueue {
    static final String QUEUE = "starhub.marketing.claims";
    static final String TYPE = "ClaimAccepted";
    private final boolean enabled;
    private final EventPublisher publisher;
    private final String management;
    private final String vhost;
    private final String auth;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    ClaimQueue(Environment env, @Value("${starhub.marketing.async.enabled:true}") boolean enabled) {
        this.enabled = enabled;
        this.publisher = enabled ? new EventPublisher(env::getRequiredProperty, "starhub-marketing-relay",
                Map.of(QUEUE, TYPE)) : null;
        String url = env.getProperty("starhub.marketing.rabbit.management-url", "");
        this.management = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        this.vhost = env.getProperty("spring.rabbitmq.virtual-host", "/");
        this.auth = "Basic " + Base64.getEncoder().encodeToString((env.getProperty("spring.rabbitmq.username", "")
                + ":" + env.getProperty("spring.rabbitmq.password", "")).getBytes(StandardCharsets.UTF_8));
    }

    boolean enabled() {
        return enabled;
    }

    void publish(String requestId, byte[] body, String traceId) throws Exception {
        if (!enabled) throw new IllegalStateException("RabbitMQ disabled");
        publisher.publish(requestId, TYPE, body, traceId);
    }

    /** Ready messages in the claim queue; -1 when unknown. */
    long backlog() {
        return enabled ? publisher.backlog(QUEUE) : -1;
    }

    /**
     * Shared queue statistics. The claim queue carries every campaign, so these numbers cannot be
     * attributed to one campaign. unacked and consumers are null when no management API is configured
     * or it cannot be reached; source says where the numbers come from.
     */
    public record QueueStats(long ready, Long unacked, Integer consumers, String source) {}

    QueueStats stats() {
        if (!enabled) return new QueueStats(-1, null, null, "DISABLED");
        if (!management.isEmpty()) {
            try {
                var request = HttpRequest.newBuilder(URI.create(management + "/api/queues/"
                                + URLEncoder.encode(vhost, StandardCharsets.UTF_8).replace("+", "%20") + "/" + QUEUE))
                        .timeout(Duration.ofSeconds(3)).header("Authorization", auth).GET().build();
                var response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    var node = JsonMapper.builder().build().readTree(response.body());
                    // The management API samples queue statistics (every 5 s by default): the live
                    // ready count still comes from AMQP, unacked is the latest sample.
                    return new QueueStats(backlog(), node.path("messages_unacknowledged").asLong(),
                            node.path("consumers").asInt(), "AMQP+MANAGEMENT_API");
                }
            } catch (Exception unavailable) {
                // fall back to AMQP below; unacked stays unknown
            }
        }
        return new QueueStats(backlog(), null, null, "AMQP");
    }

    @PreDestroy
    void close() {
        if (publisher != null) publisher.close();
    }
}
