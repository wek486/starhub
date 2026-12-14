package com.starhub.marketing;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Limited-quantity campus vouchers: Redis admission, Stream → RabbitMQ relay, MySQL issuing. */
@SpringBootApplication
@EnableScheduling
@EnableFeignClients(clients = CoreClient.class)
public class MarketingApplication {
    public static void main(String[] args) {
        SpringApplication.run(MarketingApplication.class, args);
    }
}
