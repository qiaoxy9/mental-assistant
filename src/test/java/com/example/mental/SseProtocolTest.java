package com.example.mental;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
 properties="server.port=0")
@ActiveProfiles("full-mock")
class SseProtocolTest {
 @LocalServerPort int port;
 final ObjectMapper json=new ObjectMapper();
 @Test void chatPageAndAssetsAreServedFromSameOrigin() throws Exception {
  var client=HttpClient.newHttpClient();
  for(String path:new String[]{"/","/app.js","/style.css"}) {
   var response=client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(java.time.Duration.ofSeconds(5)).GET().build(),HttpResponse.BodyHandlers.ofString());
   assertEquals(200,response.statusCode(),path);
   assertFalse(response.body().isBlank());
   if(path.equals("/")) assertTrue(response.body().contains("慢慢说，我在听"));
  }
 }
 @Test void highRiskKeepsSupportAndAlertWhenGenerationFails() throws Exception {
  var response = send("{\"sessionId\":\"protocol-high-fail\",\"message\":\"[HIGH] [GEN_FAIL]\"}");
  assertTrue(response.body().contains("event:alert"));
  assertTrue(response.body().contains("event:token"));
  assertTrue(response.body().contains("event:response_degraded"));
  assertTrue(response.body().contains("GENERATION_FAILED"));
  assertTrue(response.body().contains("event:done"));
 }
 @Test void unknownRiskUsesConsultationGenerationWithoutAlert() throws Exception {
  var response = send("{\"sessionId\":\"protocol-unknown\",\"message\":\"没有模拟标签的测试消息\"}");
  assertTrue(response.body().contains("CLASSIFICATION_UNAVAILABLE"));
  assertTrue(response.body().contains("mock-doc-1"));
  assertTrue(response.body().contains("模拟生成"));
  assertTrue(response.body().contains("event:done"));
  assertFalse(response.body().contains("event:alert"));
 }
 private HttpResponse<String> send(String body) throws Exception {
  return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/chat/stream"))
   .timeout(java.time.Duration.ofSeconds(5)).header("Content-Type","application/json").header("X-Request-ID","untrusted")
   .POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
 }
 @Test void everyEventIsJsonWithSameServerRequestId() throws Exception {
  var r=send("{\"sessionId\":\"protocol-high\",\"message\":\"[HIGH] test\"}");
  String id=r.headers().firstValue("X-Request-ID").orElseThrow();
  assertNotEquals("untrusted",id);
  int count=0;
  for(String line:r.body().split("\\R")) if(line.startsWith("data:")) {
   var node=json.readTree(line.substring(5)); count++;
   assertEquals(id,node.get("requestId").asText());
   assertTrue(node.has("type")); assertTrue(node.has("code")); assertTrue(node.has("payload"));
  }
  assertEquals(8,count);
  assertTrue(r.body().contains("mock-doc-1"));
  assertTrue(r.body().contains("模拟生成"));
 }
 @Test void generationErrorHasCodeAndNoDone() throws Exception {
  var r=send("{\"sessionId\":\"protocol-fail\",\"message\":\"[CHAT] [GEN_FAIL]\"}");
  assertTrue(r.body().contains("GENERATION_FAILED"));
  assertFalse(r.body().contains("event:done"));
  assertFalse(r.body().contains("Simulated generation failure"));
 }
 @Test void invalidInputUsesJsonErrorAndRequestId() throws Exception {
  var r=send("{\"sessionId\":\"\",\"message\":\"\"}");
  assertEquals(400,r.statusCode());
  var node=json.readTree(r.body());
  assertEquals("INVALID_REQUEST",node.get("code").asText());
  assertEquals(r.headers().firstValue("X-Request-ID").orElseThrow(),node.get("requestId").asText());
 }
 @Test void normalWebFluxResponseStreamsTokensThenDoneAndCanBeDeleted() throws Exception {
  var r=send("{\"sessionId\":\"protocol-chat\",\"message\":\"[CHAT] hello\"}");
  assertEquals(200,r.statusCode());
  assertTrue(r.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
  assertEquals(3,r.body().split("event:token",-1).length-1);
  assertTrue(r.body().lastIndexOf("event:done")>r.body().lastIndexOf("event:token"));
  var deleted=HttpClient.newHttpClient().send(HttpRequest.newBuilder(
   URI.create("http://127.0.0.1:"+port+"/api/sessions/protocol-chat")).timeout(java.time.Duration.ofSeconds(5)).DELETE().build(),HttpResponse.BodyHandlers.ofString());
  assertEquals(200,deleted.statusCode());
 }
 @Test void malformedJsonIsRejectedBeforeStreamStarts() throws Exception {
  var r=send("{invalid");
  assertEquals(400,r.statusCode());
  assertEquals("INVALID_REQUEST",json.readTree(r.body()).get("code").asText());
  assertFalse(r.body().contains("event:token"));
 }
 @Test void httpDisconnectCancelsStreamAndReleasesSession() throws Exception {
  var client=HttpClient.newHttpClient();
  var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/chat/stream"))
   .timeout(java.time.Duration.ofSeconds(5)).header("Content-Type","application/json")
   .POST(HttpRequest.BodyPublishers.ofString("{\"sessionId\":\"http-cancel\",\"message\":\"[CHAT] [HOLD]\"}")).build();
  var stream=client.send(request,HttpResponse.BodyHandlers.ofInputStream());
  // HttpRequest 超时不保证覆盖 InputStream 后续读取，单独设置流关闭期限。
  var watchdog=java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
  var deadline=watchdog.schedule(() -> { try { stream.body().close(); } catch(java.io.IOException ignored) {} },5,java.util.concurrent.TimeUnit.SECONDS);
  try(var reader=new java.io.BufferedReader(new java.io.InputStreamReader(stream.body()))) {
   String line; boolean token=false;
   while((line=reader.readLine())!=null) if(line.equals("event:token")) { token=true; break; }
   assertTrue(token);
   var conflict=send("{\"sessionId\":\"http-cancel\",\"message\":\"[CHAT] concurrent\"}");
   assertTrue(conflict.body().contains("SESSION_BUSY"));
  } finally { deadline.cancel(false); watchdog.shutdownNow(); }
  // 等待 TCP 关闭传播到 Reactor；重试断言有界，不以固定 sleep 猜时序。
  org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).untilAsserted(() -> {
   var next=send("{\"sessionId\":\"http-cancel\",\"message\":\"[CHAT] next\"}");
   assertTrue(next.body().contains("event:done"));
  });
 }
}
