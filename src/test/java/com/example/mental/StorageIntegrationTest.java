package com.example.mental;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "RUN_STORAGE_INTEGRATION", matches = "true")
class StorageIntegrationTest {
    @Test
    void persistsJsonAcrossStoreRestartAndFallsBackWhenRedisDataIsCorrupt() throws Exception {
        String url = required("MEMORY_MYSQL_URL");
        String user = required("MEMORY_MYSQL_USER");
        String password = required("MEMORY_MYSQL_PASSWORD");
        int redisPort = Integer.parseInt(required("STORAGE_TEST_REDIS_PORT"));
        var config = new RedisStandaloneConfiguration("127.0.0.1", redisPort);
        var client = LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(2)).build();
        var factory = new LettuceConnectionFactory(config, client);
        factory.afterPropertiesSet();

        String id = "storage-it-" + UUID.randomUUID();
        var json = new ObjectMapper();
        var redis = new StringRedisTemplate(factory);
        var cache = new RedisConversationCache(redis, json);
        boolean isolated = "true".equals(System.getenv("STORAGE_TEST_ISOLATED"));
        boolean legacy = "true".equals(System.getenv("STORAGE_TEST_LEGACY"));
        if (legacy) {
            assertTrue(isolated, "Legacy migration fixtures require a disposable empty database");
            try (var connection = DriverManager.getConnection(url, user, password);
                 var statement = connection.createStatement()) {
                statement.executeUpdate("""
                    CREATE TABLE conversation_memory (
                        session_id VARBINARY(400) PRIMARY KEY, snapshot JSON NOT NULL
                    )
                    """);
                statement.executeUpdate("""
                    INSERT INTO conversation_memory VALUES ('legacy-fixture', '{"summary":"legacy","turns":[]}')
                    """);
            }
        }
        var pool = new MemoryConfiguration().memoryDataSource(url, user, password, true);
        var store = store(json, cache, pool, Duration.ofDays(30));
        var snapshot = new ConversationMemory.Snapshot("虚构摘要",
            java.util.stream.IntStream.range(0, 8)
                .mapToObj(i -> new ConversationMemory.StoredTurn("用户 " + i, "助手 " + i)).toList());
        String firstKey = null;
        String restartedKey = null;
        try {
            if (legacy) {
                assertEquals("legacy", store.load("legacy-fixture").summary());
                store.delete("legacy-fixture");
            }
            assertEquals(List.of(), store.load(id).turns());
            store.save(id, snapshot);
            assertEquals(snapshot, store.load(id));
            firstKey = onlyKey(redis, id);
            assertTtl(redis, firstKey);
            try (var connection = DriverManager.getConnection(url, user, password);
                 var statement = connection.prepareStatement("""
                     SELECT JSON_TYPE(snapshot), JSON_LENGTH(snapshot, '$.turns')
                     FROM conversation_memory WHERE session_id = ?
                     """)) {
                statement.setBytes(1, id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                try (var rows = statement.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals("OBJECT", rows.getString(1));
                    assertEquals(8, rows.getInt(2));
                }
            }

            // A fresh store and cache use a new namespace and reload the snapshot from MySQL.
            try (var restartedPool = new MemoryConfiguration().memoryDataSource(url, user, password, true)) {
                var restarted = store(json, new RedisConversationCache(redis, json), restartedPool, Duration.ofDays(30));
                assertEquals(snapshot, restarted.load(id));
                var keys = redis.keys("mental:conversation:*:" + id);
                assertNotNull(keys);
                assertEquals(2, keys.size());
                String originalKey = firstKey;
                restartedKey = keys.stream().filter(key -> !key.equals(originalKey)).findFirst().orElseThrow();
                assertTtl(redis, restartedKey);

                redis.opsForValue().set(firstKey, "{broken", Duration.ofMinutes(1));
                assertEquals(snapshot, store.load(id));
                var updated = new ConversationMemory.Snapshot("更新后的虚构摘要", snapshot.turns());
                store.save(id, updated);
                redis.opsForValue().set(firstKey, json.writeValueAsString(snapshot), Duration.ofMinutes(1));
                assertEquals(updated, store.load(id));

                restarted.delete(id);
                assertFalse(Boolean.TRUE.equals(redis.hasKey(restartedKey)));
                assertEquals(List.of(), store.load(id).turns());
            }

            if (isolated) {
                redis.delete(firstKey);
                var expiring = store(json, new RedisConversationCache(redis, json), pool, Duration.ofSeconds(2));
                expiring.save(id, snapshot);
                String expiringKey = onlyKey(redis, id);
                assertTrue(redis.getExpire(expiringKey, TimeUnit.MILLISECONDS) <= 2000);
                long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                while (Boolean.TRUE.equals(redis.hasKey(expiringKey)) && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                assertFalse(Boolean.TRUE.equals(redis.hasKey(expiringKey)));
                while (System.nanoTime() < deadline && !expiring.load(id).equals(ConversationMemory.EMPTY)) {
                    Thread.sleep(50);
                }
                assertEquals(ConversationMemory.EMPTY, expiring.load(id));
                assertTrue(expiring.purgeExpired() >= 1);
                try (var connection = pool.getConnection();
                     var query = connection.prepareStatement("SELECT 1 FROM conversation_memory WHERE session_id=?")) {
                    query.setBytes(1, id.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    try (var rows = query.executeQuery()) {
                        assertFalse(rows.next());
                    }
                }
                verifyApplicationRestart(id, snapshot, redisPort);
            }
        } finally {
            try {
                store.delete(id);
                if (firstKey != null) redis.delete(firstKey);
                if (restartedKey != null) redis.delete(restartedKey);
            } finally {
                pool.close();
                factory.destroy();
            }
        }
    }

    private static void verifyApplicationRestart(String id, ConversationMemory.Snapshot snapshot,
                                                 int redisPort) {
        try (var first = startApplication(redisPort)) {
            first.getBean(ConversationMemory.class).save(id, snapshot);
        }
        try (var restarted = startApplication(redisPort)) {
            var memory = restarted.getBean(ConversationMemory.class);
            assertEquals(snapshot, memory.load(id));
            var events = restarted.getBean(ConversationService.class)
                .stream(new Contracts.Request(id, "[CHAT] 续聊"))
                .collectList().block(Duration.ofSeconds(10));
            assertNotNull(events);
            assertEquals("done", events.getLast().type());
            assertEquals(8, memory.load(id).turns().size());
            restarted.getBean(ConversationService.class).clear(id);
            assertEquals(ConversationMemory.EMPTY, memory.load(id));
        }
    }

    private static ConfigurableApplicationContext startApplication(int redisPort) {
        return new SpringApplicationBuilder(Application.class)
            .profiles("full-mock", "mysql-memory", "redis-memory")
            .run("--server.port=0", "--spring.data.redis.url=redis://127.0.0.1:" + redisPort);
    }

    private static MysqlConversationMemory store(ObjectMapper json, RedisConversationCache cache,
                                                javax.sql.DataSource pool, Duration retention) {
        var beans = new StaticListableBeanFactory();
        beans.addBean("cache", cache);
        return new MysqlConversationMemory(json, beans.getBeanProvider(RedisConversationCache.class),
            pool, retention);
    }

    private static String onlyKey(StringRedisTemplate redis, String id) {
        var keys = redis.keys("mental:conversation:*:" + id);
        assertNotNull(keys);
        assertEquals(1, keys.size());
        return keys.iterator().next();
    }

    private static void assertTtl(StringRedisTemplate redis, String key) {
        Long ttl = redis.getExpire(key, TimeUnit.SECONDS);
        assertNotNull(ttl);
        assertTrue(ttl > 0 && ttl <= 1800, "Expected a positive cache TTL of at most 30 minutes");
    }

    private static String required(String name) {
        String value = System.getenv(name);
        assertTrue(value != null && !value.isBlank(), () -> "Missing " + name);
        return value;
    }
}
