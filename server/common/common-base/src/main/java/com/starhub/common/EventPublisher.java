package com.starhub.common;

import com.rabbitmq.client.*;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Durable, confirmed, mandatory publish to the starhub.events direct exchange. Declares the durable
 * queues it routes to, so a message can never be confirmed while nothing is bound. {@link #publish}
 * returns only after the broker confirmed the message and did not return it as unroutable; any
 * other outcome throws and the caller must treat the message as not sent.
 */
public final class EventPublisher implements AutoCloseable {
    public static final String EXCHANGE = "starhub.events";
    private final ConnectionFactory factory = new ConnectionFactory();
    private final AtomicBoolean returned = new AtomicBoolean();
    private final Map<String, String> queues;
    private final String name;
    private Connection connection;
    private Channel channel;

    /** @param queues queue name to routing key (event type) */
    public EventPublisher(Function<String, String> property, String name, Map<String, String> queues) {
        this.name = name;
        this.queues = Map.copyOf(queues);
        factory.setHost(property.apply("spring.rabbitmq.host"));
        factory.setPort(Integer.parseInt(property.apply("spring.rabbitmq.port")));
        factory.setUsername(property.apply("spring.rabbitmq.username"));
        factory.setPassword(property.apply("spring.rabbitmq.password"));
        factory.setVirtualHost(property.apply("spring.rabbitmq.virtual-host"));
        factory.setAutomaticRecoveryEnabled(false);
        factory.setConnectionTimeout(3000);
        factory.setHandshakeTimeout(3000);
        factory.setChannelRpcTimeout(3000);
    }

    private void connect() throws IOException, java.util.concurrent.TimeoutException {
        close();
        connection = factory.newConnection(name);
        channel = connection.createChannel();
        channel.exchangeDeclare(EXCHANGE, BuiltinExchangeType.DIRECT, true);
        for (var queue : queues.entrySet()) {
            channel.queueDeclare(queue.getKey(), true, false, false, null);
            channel.queueBind(queue.getKey(), EXCHANGE, queue.getValue());
        }
        channel.confirmSelect();
        channel.addReturnListener(message -> returned.set(true));
    }

    /** One outstanding publish. RabbitMQ sends basic.return before the matching confirm. */
    public void publish(String messageId, String type, byte[] body) throws Exception {
        publish(messageId, type, body, null);
    }

    /** V0.15: requestId (when a valid ID) travels as the AMQP correlation ID; see {@link EventInbox}. */
    public synchronized void publish(String messageId, String type, byte[] body, String requestId) throws Exception {
        try {
            if (channel == null || !channel.isOpen()) connect();
            var properties = new AMQP.BasicProperties.Builder().messageId(messageId).type(type)
                    .correlationId(RequestIds.valid(requestId) ? requestId : null)
                    .contentType("application/json").deliveryMode(2).build();
            returned.set(false);
            channel.basicPublish(EXCHANGE, type, true, properties, body);
            channel.waitForConfirmsOrDie(5000);
            if (returned.get()) throw new IOException("No route for " + type);
        } catch (Exception failure) {
            close();
            throw failure;
        }
    }

    /** Messages ready in a queue this publisher declared; -1 when the broker cannot be asked. */
    public synchronized long backlog(String queue) {
        try {
            if (channel == null || !channel.isOpen()) connect();
            return channel.queueDeclarePassive(queue).getMessageCount();
        } catch (Exception unavailable) {
            close();
            return -1;
        }
    }

    @Override
    public synchronized void close() {
        if (connection != null) connection.abort(1000);
        channel = null;
        connection = null;
    }
}
