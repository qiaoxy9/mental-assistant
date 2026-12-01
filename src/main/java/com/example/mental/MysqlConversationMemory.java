package com.example.mental;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.scheduling.annotation.Scheduled;
import org.slf4j.LoggerFactory;

@Component
@Profile("mysql-memory")
final class MysqlConversationMemory implements ConversationMemory {
    private final ObjectMapper json;
    private final DataSource pool;
    private final RedisConversationCache cache;
    private final long retentionSeconds;

    MysqlConversationMemory(ObjectMapper json, ObjectProvider<RedisConversationCache> cache,
                            DataSource pool, @Value("${app.memory-retention:30d}") Duration retention) {
        this.json = json;
        this.pool = pool;
        this.cache = cache.getIfAvailable();
        this.retentionSeconds = retention.toSeconds();
        if (retentionSeconds <= 0) throw new IllegalArgumentException("memory retention must be at least one second");
    }

    @Override public Snapshot load(String id) {
        if (cache != null) {
            Snapshot cached = cache.get(id);
            if (cached != null) return cached;
        }
        long started = System.nanoTime();
        try (var connection = pool.getConnection();
             var statement = connection.prepareStatement("""
                 SELECT snapshot, TIMESTAMPDIFF(SECOND, CURRENT_TIMESTAMP(6),
                        TIMESTAMPADD(SECOND, ?, updated_at))
                 FROM conversation_memory
                 WHERE session_id = ? AND updated_at > TIMESTAMPADD(SECOND, -?, CURRENT_TIMESTAMP(6))
                 """)) {
            statement.setLong(1, retentionSeconds);
            statement.setBytes(2, key(id));
            statement.setLong(3, retentionSeconds);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return EMPTY;
                Snapshot snapshot = json.readValue(rows.getString(1), Snapshot.class);
                if (cache != null) cache.put(id, snapshot, remaining(rows.getLong(2), started));
                return snapshot;
            }
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("Could not load conversation memory", e);
        }
    }

    @Override public void save(String id, Snapshot snapshot) {
        if (cache != null) cache.evict(id);
        long started = System.nanoTime();
        try (var connection = pool.getConnection();
             var statement = connection.prepareStatement("""
                 INSERT INTO conversation_memory (session_id, snapshot) VALUES (?, ?)
                 ON DUPLICATE KEY UPDATE snapshot = ?, updated_at = CURRENT_TIMESTAMP(6)
                 """)) {
            String payload = json.writeValueAsString(snapshot);
            statement.setBytes(1, key(id));
            statement.setString(2, payload);
            statement.setString(3, payload);
            statement.executeUpdate();
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException("Could not save conversation memory", e);
        }
        if (cache != null) cache.put(id, snapshot, remaining(retentionSeconds, started));
    }

    @Override public void delete(String id) {
        if (cache != null) cache.evict(id);
        try (var connection = pool.getConnection();
             var statement = connection.prepareStatement(
                 "DELETE FROM conversation_memory WHERE session_id = ?")) {
            statement.setBytes(1, key(id));
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not delete conversation memory", e);
        }
    }

    private byte[] key(String id) {
        return id.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static Duration remaining(long seconds, long started) {
        return Duration.ofSeconds(seconds).minusNanos(System.nanoTime() - started);
    }

    @Scheduled(fixedDelayString = "${app.memory-cleanup-interval:10m}")
    void cleanExpired() {
        try {
            purgeExpired();
        } catch (SQLException e) {
            LoggerFactory.getLogger(MysqlConversationMemory.class)
                .warn("Conversation memory cleanup failed ({})", e.getClass().getSimpleName());
        }
    }

    int purgeExpired() throws SQLException {
        try (var connection = pool.getConnection();
             var statement = connection.prepareStatement("""
                 DELETE FROM conversation_memory
                 WHERE updated_at <= TIMESTAMPADD(SECOND, -?, CURRENT_TIMESTAMP(6))
                 ORDER BY updated_at LIMIT 1000
                 """)) {
            statement.setLong(1, retentionSeconds);
            return statement.executeUpdate();
        }
    }
}
