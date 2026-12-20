package com.starhub.gateway.ratelimit;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RateLimitProperties.class)
class RateLimitConfiguration {
    @Bean
    RateLimiter rateLimiter(RateLimitProperties props, ReactiveStringRedisTemplate redis) {
        return new RateLimiter(props, redis);
    }

    @Bean
    RateLimitFilter rateLimitFilter(RateLimiter limiter) {
        return new RateLimitFilter(limiter);
    }

    @Bean
    ClientIpFilter clientIpFilter(RateLimiter limiter) {
        return new ClientIpFilter(limiter);
    }
}
