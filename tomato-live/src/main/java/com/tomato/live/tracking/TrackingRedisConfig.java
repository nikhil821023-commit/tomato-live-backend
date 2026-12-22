package com.tomato.live.tracking;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

@Configuration
public class TrackingRedisConfig {

    @Bean
    public RedisMessageListenerContainer trackingListenerContainer(RedisConnectionFactory factory,
                                                                   TrackingHub hub) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);

        // One thread handles messages, so pings reach the hub in the order they arrived.
        // The hub only hands work to its shards, so this thread is never blocked for long.
        container.setTaskExecutor(Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "tracking-redis-dispatch");
            t.setDaemon(true);
            return t;
        }));
        // The subscription itself needs its own thread, separate from the one above
        container.setSubscriptionExecutor(new SimpleAsyncTaskExecutor("tracking-redis-sub-"));

        container.addMessageListener(
                (message, pattern) -> hub.handleLocationMessage(new String(message.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(TrackingPublisher.LOCATION_CHANNEL));
        container.addMessageListener(
                (message, pattern) -> hub.handleOrderMessage(new String(message.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(TrackingPublisher.ORDER_CHANNEL));
        return container;
    }
}