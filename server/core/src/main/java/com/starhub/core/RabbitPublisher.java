package com.starhub.core;

import com.rabbitmq.client.*;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="starhub.outbox.enabled", havingValue="true")
class RabbitPublisher {
    private static final String EXCHANGE = "starhub.events";
    private final ConnectionFactory factory = new ConnectionFactory();
    private final AtomicBoolean returned = new AtomicBoolean();
    private Connection connection;
    private Channel channel;

    RabbitPublisher(@Value("${spring.rabbitmq.host:127.0.0.1}") String host,
                    @Value("${spring.rabbitmq.port:5672}") int port,
                    @Value("${spring.rabbitmq.username:guest}") String user,
                    @Value("${spring.rabbitmq.password:guest}") String password,
                    @Value("${spring.rabbitmq.virtual-host:/}") String virtualHost) {
        factory.setHost(host);
        factory.setPort(port);
        factory.setUsername(user);
        factory.setPassword(password);
        factory.setVirtualHost(virtualHost);
        factory.setConnectionTimeout(3000);
        factory.setHandshakeTimeout(3000);
        factory.setChannelRpcTimeout(3000);
        factory.setAutomaticRecoveryEnabled(false);
    }

    private void connect() throws Exception {
        disconnect();
        connection = factory.newConnection("starhub-outbox");
        channel = connection.createChannel();
        channel.exchangeDeclare(EXCHANGE, BuiltinExchangeType.DIRECT, true);
        bind("starhub.search", "ListingChanged");
        // Independent copy for cache invalidation; never shares a queue with the search consumer.
        bind("starhub.listing-cache", "ListingChanged");
        bind("starhub.orders", "OrderChanged");
        channel.confirmSelect();
        channel.addReturnListener(message -> returned.set(true));
    }

    private void bind(String queue, String type) throws IOException {
        channel.queueDeclare(queue, true, false, false, null);
        channel.queueBind(queue, EXCHANGE, type);
    }

    // One outstanding publish. Rabbit sends basic.return before the corresponding confirm.
    synchronized void publish(String id, String type, byte[] body, String requestId) throws Exception {
        try {
            if (channel == null || !channel.isOpen()) connect();
            // V0.15: the request that wrote the outbox row, as the AMQP correlation ID.
            var properties = new AMQP.BasicProperties.Builder().messageId(id).type(type)
                    .correlationId(com.starhub.common.RequestIds.valid(requestId) ? requestId : null)
                    .contentType("application/json").deliveryMode(2).build();
            returned.set(false);
            channel.basicPublish(EXCHANGE, type, true, properties, body);
            channel.waitForConfirmsOrDie(5000);
            if (returned.get()) throw new IOException("No route for event");
        } catch (Exception failure) {
            disconnect();
            throw failure;
        }
    }

    @PreDestroy
    synchronized void disconnect() {
        channel = null;
        if (connection != null) connection.abort(1000);
        connection = null;
    }
}
