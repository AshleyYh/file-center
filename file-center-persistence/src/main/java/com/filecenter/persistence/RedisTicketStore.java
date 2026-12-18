package com.filecenter.persistence;

import org.springframework.data.redis.core.StringRedisTemplate;
import java.time.Duration;

/** Opaque, short-lived capabilities shared by all HTTP nodes. */
public final class RedisTicketStore implements TicketStore {
    private final StringRedisTemplate redis;

    public RedisTicketStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        redis.opsForValue().set(key, value, ttl);
    }

    @Override
    public String get(String key) {
        return redis.opsForValue().get(key);
    }
}
