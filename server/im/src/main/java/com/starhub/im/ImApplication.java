package com.starhub.im;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * V0.9 product chat: one conversation per listing, buyer and seller; MySQL is the source of truth
 * (gap-free seq per conversation, idempotent clientMsgId, transactional outbox); pushes travel over
 * WebSocket, routed between instances through Redis.
 */
@SpringBootApplication
@EnableScheduling
@EnableFeignClients(clients = {CoreClient.class,OrderDirectory.class})
public class ImApplication {
    public static void main(String[] args) {
        SpringApplication.run(ImApplication.class, args);
    }
}
