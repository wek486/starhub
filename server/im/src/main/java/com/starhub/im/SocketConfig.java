package com.starhub.im;

import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

/**
 * Registers the chat socket (allowed page origins only; a browser on another site cannot open it)
 * and this node's Redis channel for frames routed from other instances.
 */
@Configuration
@EnableWebSocket
class SocketConfig implements WebSocketConfigurer {
    private final ChatSocket socket;
    private final String[] origins;

    SocketConfig(ChatSocket socket, @Value("${starhub.im.allowed-origins}") String origins) {
        this.socket = socket;
        this.origins = Arrays.stream(origins.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toArray(String[]::new);
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(socket, ImGuard.SOCKET).setAllowedOrigins(origins);
    }

    @Bean
    ServletServerContainerFactoryBean socketContainer() {
        var container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(16 * 1024);
        container.setMaxBinaryMessageBufferSize(1024);
        return container;
    }

    @Bean
    RedisMessageListenerContainer routedFrames(RedisConnectionFactory redis, Router router) {
        var container = new RedisMessageListenerContainer();
        container.setConnectionFactory(redis);
        container.addMessageListener(router, new ChannelTopic(router.channel(router.nodeId)));
        return container;
    }
}
