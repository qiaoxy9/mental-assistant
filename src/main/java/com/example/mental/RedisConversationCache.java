package com.example.mental;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;

@Component
@Profile("mysql-memory & redis-memory")
final class RedisConversationCache {
    private static final Duration TTL = Duration.ofMinutes(30);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private String prefix = newPrefix();
    private long retryAt;
    private boolean paused;
    @Value("${app.redis-retry-delay:30s}")
    private Duration retryDelay = Duration.ofSeconds(30);

    RedisConversationCache(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    ConversationMemory.Snapshot get(String id) {
        String namespace = namespace();
        if (namespace == null) return null;
        try {
            String payload = redis.opsForValue().get(namespace + id);
            if (payload == null) return null;
            var snapshot = json.readValue(payload, ConversationMemory.Snapshot.class);
            synchronized (this) {
                return !paused && prefix.equals(namespace) ? snapshot : null;
            }
        } catch (RuntimeException | JsonProcessingException e) {
            pause(namespace, e);
            return null;
        }
    }

    void put(String id, ConversationMemory.Snapshot snapshot, Duration remaining) {
        String namespace = namespace();
        if (namespace == null || remaining.toMillis() < 1) return;
        try {
            Duration ttl = remaining.compareTo(TTL) < 0 ? remaining : TTL;
            redis.opsForValue().set(namespace + id, json.writeValueAsString(snapshot), ttl);
        } catch (RuntimeException | JsonProcessingException e) {
            pause(namespace, e);
        }
    }

    void evict(String id) {
        String namespace = namespace();
        if (namespace == null) return;
        try {
            redis.delete(namespace + id);
        } catch (RuntimeException e) {
            pause(namespace, e);
        }
    }

    private synchronized String namespace() {
        if (paused) {
            if (System.nanoTime() - retryAt < 0) return null;
            prefix = newPrefix();
            paused = false;
        }
        return prefix;
    }

    private synchronized void pause(String namespace, Exception cause) {
        if (!paused && prefix.equals(namespace)) {
            retryAt = System.nanoTime() + retryDelay.toNanos();
            paused = true;
            LoggerFactory.getLogger(RedisConversationCache.class)
                .warn("Redis conversation cache paused ({})", cause.getClass().getSimpleName());
        }
    }

    private static String newPrefix() {
        return "mental:conversation:" + UUID.randomUUID() + ":";
    }
}
