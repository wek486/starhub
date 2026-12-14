package com.starhub.common;

import com.rabbitmq.client.*;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/** Single-threaded, bounded poll. Closing the channel redelivers unacknowledged work. */
public final class EventInbox implements AutoCloseable {
    private final ConnectionFactory factory = new ConnectionFactory();
    private final String queue;
    private final String type;
    private Connection connection;
    private Channel channel;
    private final AtomicBoolean returned = new AtomicBoolean();

    public EventInbox(Function<String,String> property, String queue, String type) {
        this.queue = queue;
        this.type = type;
        factory.setHost(property.apply("spring.rabbitmq.host"));
        factory.setPort(Integer.parseInt(property.apply("spring.rabbitmq.port")));
        factory.setUsername(property.apply("spring.rabbitmq.username"));
        factory.setPassword(property.apply("spring.rabbitmq.password"));
        factory.setVirtualHost(property.apply("spring.rabbitmq.virtual-host"));
        factory.setAutomaticRecoveryEnabled(false);
        factory.setConnectionTimeout(2000);
        factory.setHandshakeTimeout(3000);
        factory.setChannelRpcTimeout(3000);
    }

    public interface Handler { void accept(byte[] body) throws Exception; }

    public synchronized void poll(Handler handler) throws Exception {
        try {
            if (channel == null || !channel.isOpen()) {
                close();
                connection = factory.newConnection(queue);
                channel = connection.createChannel();
                channel.exchangeDeclare("starhub.events", BuiltinExchangeType.DIRECT, true);
                channel.queueDeclare(queue, true, false, false, null);
                channel.queueBind(queue, "starhub.events", type);
                channel.queueDeclare(queue+".invalid", true, false, false, null);
                channel.queueBind(queue+".invalid", "starhub.events", queue+".invalid");
                channel.confirmSelect();
                channel.addReturnListener(message -> returned.set(true));
            }
            for (int i=0; i<50; i++) {
                var message = channel.basicGet(queue, false);
                if (message == null) return;
                // V0.15: the publisher's request ID is the correlation ID; the handler logs under it.
                String requestId = message.getProps() == null ? null : message.getProps().getCorrelationId();
                if (RequestIds.valid(requestId)) org.slf4j.MDC.put(RequestIds.MDC_KEY, requestId);
                try {
                    handler.accept(message.getBody());
                } catch (IllegalArgumentException malformed) {
                    returned.set(false);
                    channel.basicPublish("starhub.events",queue+".invalid",true,MessageProperties.PERSISTENT_BASIC,message.getBody());
                    channel.waitForConfirmsOrDie(3000);
                    if (returned.get()) throw new IOException("Invalid event queue unavailable");
                } finally {
                    org.slf4j.MDC.remove(RequestIds.MDC_KEY);
                }
                channel.basicAck(message.getEnvelope().getDeliveryTag(),false);
            }
        } catch (Exception failure) {
            close();
            throw failure;
        }
    }

    public synchronized void close() {
        if (connection != null) connection.abort(1000);
        channel = null;
        connection = null;
    }
}
