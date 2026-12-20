package com.portfolio.ratelimiter.playground;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/** Optional demo UI. The RateGuard service neither knows about it nor depends on it. */
@SpringBootApplication
@EnableConfigurationProperties(PlaygroundProperties.class)
public class PlaygroundApplication {

    public static void main(String[] args) {
        BackendClient.disableAutomaticRetries();
        SpringApplication.run(PlaygroundApplication.class, args);
    }
}
