package com.example.mental;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** 故障注入测试，不需要真实数据库；不替代 MySQL/Redis 部署集成测试。 */
class StorageFailureTest {
 @Test void redisReadFailureDisablesCacheAndAllowsMysqlFallback() {
  var redis=mock(StringRedisTemplate.class);
  @SuppressWarnings("unchecked") ValueOperations<String,String> ops=mock(ValueOperations.class);
  when(redis.opsForValue()).thenReturn(ops);
  when(ops.get(anyString())).thenThrow(new IllegalStateException("redis offline"));
  var cache=new RedisConversationCache(redis,new ObjectMapper());
  assertNull(cache.get("id")); assertNull(cache.get("id"));
  cache.put("id",ConversationMemory.EMPTY,java.time.Duration.ofMinutes(30)); cache.evict("id");
  verify(ops,times(1)).get(anyString()); verifyNoMoreInteractions(ops);
 }
 @Test void corruptRedisPayloadFallsBackWithoutLeakingContent() {
  var redis=mock(StringRedisTemplate.class);
  @SuppressWarnings("unchecked") ValueOperations<String,String> ops=mock(ValueOperations.class);
  when(redis.opsForValue()).thenReturn(ops); when(ops.get(anyString())).thenReturn("invalid-json");
  var cache=new RedisConversationCache(redis,new ObjectMapper());
  assertNull(cache.get("id")); assertNull(cache.get("id"));
  verify(ops,times(1)).get(anyString());
 }
 @Test void recoveryUsesFreshNamespaceInsteadOfReadingStaleKeys() {
  var redis = mock(StringRedisTemplate.class);
  @SuppressWarnings("unchecked") ValueOperations<String,String> ops=mock(ValueOperations.class);
  when(redis.opsForValue()).thenReturn(ops);
  when(ops.get(anyString())).thenThrow(new IllegalStateException("offline")).thenReturn(null);
  var cache = new RedisConversationCache(redis, new ObjectMapper());
  org.springframework.test.util.ReflectionTestUtils.setField(cache, "retryDelay", java.time.Duration.ZERO);
  assertNull(cache.get("session"));
  assertNull(cache.get("session"));
  var keys = org.mockito.ArgumentCaptor.forClass(String.class);
  verify(ops, times(2)).get(keys.capture());
  assertNotEquals(keys.getAllValues().getFirst(), keys.getAllValues().getLast());
 }
 @Test void mysqlConnectionFailureIsSurfacedForLoadSaveAndDelete() throws Exception {
  @SuppressWarnings("unchecked") ObjectProvider<RedisConversationCache> provider=mock(ObjectProvider.class);
  var pool=mock(javax.sql.DataSource.class);
  when(pool.getConnection()).thenThrow(new SQLException("offline"));
  var memory=new MysqlConversationMemory(new ObjectMapper(),provider,pool,java.time.Duration.ofDays(30));
  assertThrows(IllegalStateException.class,() -> memory.load("id"));
  assertThrows(IllegalStateException.class,() -> memory.save("id",ConversationMemory.EMPTY));
  assertThrows(IllegalStateException.class,() -> memory.delete("id"));
 }
 @Test void failedRedisReadActuallyReadsSnapshotFromMysql() throws Exception {
  @SuppressWarnings("unchecked") ObjectProvider<RedisConversationCache> provider=mock(ObjectProvider.class);
  var cache=mock(RedisConversationCache.class); when(provider.getIfAvailable()).thenReturn(cache);
  when(cache.get("id")).thenReturn(null);
  var pool=mock(javax.sql.DataSource.class);
  var connection=mock(Connection.class);
  var query=mock(PreparedStatement.class); var rows=mock(ResultSet.class);
  when(pool.getConnection()).thenReturn(connection);
  when(connection.prepareStatement(anyString())).thenReturn(query);
  when(query.executeQuery()).thenReturn(rows); when(rows.next()).thenReturn(true);
  when(rows.getString(1)).thenReturn("{\"summary\":\"restored\",\"turns\":[]}");
  when(rows.getLong(2)).thenReturn(1800L);
  var memory=new MysqlConversationMemory(new ObjectMapper(),provider,pool,java.time.Duration.ofDays(30));
  var snapshot=memory.load("id"); assertEquals("restored",snapshot.summary());
  verify(cache).put(eq("id"),eq(snapshot),any(java.time.Duration.class));
 }
}
