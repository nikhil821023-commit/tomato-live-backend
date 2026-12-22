package com.tomato.live.dispatch;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/** Redis list of order ids waiting for dispatch. Duplicates are harmless: dispatch is idempotent. */
@Component
public class DispatchQueue {

    private static final String QUEUE_KEY = "dispatch:queue";
    private static final String DEDUPE_PREFIX = "dispatch:enq:";

    private final StringRedisTemplate redis;

    public DispatchQueue(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void enqueue(UUID orderId) {
        redis.opsForList().leftPush(QUEUE_KEY, orderId.toString());
    }

    /** Used by the reconciler so a stuck order is not re-queued on every tick. */
    public boolean enqueueIfAbsent(UUID orderId) {
        Boolean first = redis.opsForValue()
                .setIfAbsent(DEDUPE_PREFIX + orderId, "1", Duration.ofSeconds(3));
        if (Boolean.TRUE.equals(first)) {
            enqueue(orderId);
            return true;
        }
        return false;
    }

    /** Blocking pop (BRPOP): returns empty after the timeout. */
    public Optional<UUID> poll(Duration timeout) {
        String value = redis.opsForList().rightPop(QUEUE_KEY, timeout);
        if (value == null) return Optional.empty();
        try {
            return Optional.of(UUID.fromString(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public long size() {
        Long n = redis.opsForList().size(QUEUE_KEY);
        return n == null ? 0 : n;
    }
}