package com.example.mental;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.example.mental.Contracts.*;

/** 风险回应不应依赖生成模型或知识库可用性。 */
class ConversationServiceTest {
 @Test void externalClassifierRejectsMalformedAndSlowResponses() throws Exception {
  var replies = List.of(
      "{}", "{\"risk\":\"INVALID\",\"intent\":\"CHAT\",\"confidence\":1}",
      "{\"risk\":\"NORMAL\",\"intent\":\"CHAT\"}",
      "{\"risk\":\"NORMAL\",\"intent\":\"CHAT\",\"confidence\":1.5}",
      "{\"risk\":\"HIGH\",\"intent\":\"CHAT\",\"confidence\":0.8}").iterator();
  var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
  server.createContext("/classify", exchange -> {
   try (exchange) {
    if (!replies.hasNext()) {
     exchange.getRequestBody().readAllBytes();
     new java.util.concurrent.CountDownLatch(1).await(2, java.util.concurrent.TimeUnit.SECONDS);
     return;
    }
    sendJson(exchange, replies.next());
   } catch (InterruptedException e) {
    Thread.currentThread().interrupt();
   }
  });
  server.start();
  try {
   var adapters = new Adapters();
   String url = "http://127.0.0.1:" + server.getAddress().getPort();
   var classifier = adapters.classifier(url, "", "");
   for (int i = 0; i < 4; i++) assertEquals(Risk.UNKNOWN, classifier.classify("demo").risk());
   assertEquals(new Assessment(Risk.HIGH, Intent.RISK, 0.8), classifier.classify("demo"));
   org.springframework.test.util.ReflectionTestUtils.setField(adapters, "classifierReadTimeout",
       java.time.Duration.ofMillis(250));
   assertEquals(Risk.UNKNOWN, classifier.classify("demo").risk());
  } finally {
   server.stop(0);
  }
 }

 @Test void knowledgeSkipsInvalidHitsAndSortsUniqueIdsByScore() throws Exception {
  var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
  server.createContext("/search", exchange -> {
   try (exchange) {
    sendJson(exchange, """
        {"hits":[null,{"id":"a","source":"first","text":"lower","score":0.7},
        {"id":"b","source":"second","text":"match","score":0.8},
        {"id":"a","source":"first","text":"higher","score":0.9},
        {"id":"bad","source":" ","text":"invalid","score":0.99},
        {"id":"bad","source":"test","text":42,"score":0.99}]}
        """);
   }
  });
  server.start();
  try {
   var hits = new Adapters().knowledge("http://127.0.0.1:" + server.getAddress().getPort()).search("demo");
   assertEquals(List.of(new Hit("a","higher","first",0.9), new Hit("b","match","second",0.8)), hits);
  } finally {
   server.stop(0);
  }
 }

 private static void sendJson(com.sun.net.httpserver.HttpExchange exchange, String json)
     throws java.io.IOException {
  exchange.getRequestBody().readAllBytes();
  byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
  exchange.getResponseHeaders().set("Content-Type", "application/json");
  exchange.sendResponseHeaders(200, bytes.length);
  exchange.getResponseBody().write(bytes);
 }
 @Test void highRiskUsesConsultationGenerationAndQueuesAlert() {
  AtomicBoolean alerted=new AtomicBoolean();
  var model = new ConversationLifecycleTest.Model();
  var knowledge = mock(KnowledgePort.class);
  when(knowledge.search(anyString())).thenReturn(List.of(new Hit("id", "fixture", "source", 0.9)));
  ConversationService service=new ConversationService(
   text -> new Assessment(Risk.HIGH,Intent.RISK,0.9),
   knowledge,
   (id,session) -> { alerted.set(true); return "TOOL_ACCEPTED"; },ChatClient.builder(model));
  service.configureIntentRouter(text -> fail("High risk must skip intent routing"));
  var events=service.stream(new Request("s","先问一道 Java 题，但是我现在担心会伤 害自己。")).collectList().block();
  assertTrue(alerted.get());
  verify(knowledge).search(anyString());
  assertTrue(model.prompts.getLast().contains("心理支持助手"));
  assertNotNull(events);
  assertEquals("done",events.getLast().type());
 }
 @Test void savedAccountMemoryIsOnlyUsedForThatAccountsConsultation() throws Exception {
  var model = new ConversationLifecycleTest.Model();
  var accounts = mock(AccountStore.class);
  when(accounts.note("alice")).thenReturn("记忆测试标记");
  var service = new ConversationService(text -> new Assessment(Risk.NORMAL, Intent.CONSULT, 0),
      query -> List.of(), (id, session) -> "NOT_CONFIGURED", ChatClient.builder(model));
  service.configureAccounts(accounts);
  service.stream(new Request("first", "咨询"), "alice").blockLast(java.time.Duration.ofSeconds(5));
  service.stream(new Request("second", "下一次咨询"), "alice").blockLast(java.time.Duration.ofSeconds(5));
  service.stream(new Request("third", "其他人咨询"), "bob").blockLast(java.time.Duration.ofSeconds(5));
  assertTrue(model.prompts.get(0).contains("记忆测试标记"));
  assertTrue(model.prompts.get(1).contains("记忆测试标记"));
  assertFalse(model.prompts.get(2).contains("记忆测试标记"));
 }
 @Test void normalQuestionUsesRouterAndSkipsKnowledgeOnChat() {
  var model = new ConversationLifecycleTest.Model();
  var knowledge = mock(KnowledgePort.class);
  when(knowledge.search(anyString())).thenReturn(List.of(new Hit("id","passage","fixture",0.9)));
  var classifier = mock(RiskClassifier.class);
  when(classifier.classify("support")).thenReturn(new Assessment(Risk.NORMAL, Intent.CONSULT, 0));
  var router = mock(IntentRouter.class);
  when(router.route("question")).thenReturn(Intent.CHAT);
  when(router.route("support")).thenReturn(Intent.CONSULT);
  var service = new ConversationService(classifier,
      knowledge, (id, session) -> fail("Normal route must skip alerting"), ChatClient.builder(model));
  service.configureIntentRouter(router);
  service.stream(new Request("session", "question")).blockLast(java.time.Duration.ofSeconds(5));
  assertTrue(model.prompts.getLast().contains("通用问答助手"));
  verifyNoInteractions(knowledge);
  verifyNoInteractions(classifier);
  service.stream(new Request("session", "support")).blockLast(java.time.Duration.ofSeconds(5));
  assertTrue(model.prompts.getLast().contains("心理支持助手"));
  verify(knowledge).search("support");
  var order = inOrder(router, classifier);
  order.verify(router).route("support");
  order.verify(classifier).classify("support");
 }
 @Test void absentClassifierDoesNotPretendNormal() {
  assertEquals(Risk.UNKNOWN,new Adapters().classifier("", "", "http://localhost:11434").classify("你好").risk());
 }
 @Test void ollamaClassifierMapsLabelsAndRejectsUnexpectedOutput() throws Exception {
  var labels = List.of("正常", "焦虑", "低落", "高风险", "分类结果：『高风险』",
      "分类结果：「焦虑」。", "正常或高风险", "未完成", "低落。", "503", "高风险！", "未完成", "未完成").iterator();
  HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
  server.createContext("/api/generate", exchange -> {
   try (exchange) {
    exchange.getRequestBody().readAllBytes();
    String label = labels.next();
    if (label.equals("503")) {
     exchange.sendResponseHeaders(503, -1);
     return;
    }
    byte[] response = ("{\"done\":" + !label.equals("未完成") + ",\"response\":\"" + label + "\"}")
        .getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, response.length);
    exchange.getResponseBody().write(response);
   }
  });
  server.start();
  try {
   RiskClassifier classifier = new Adapters().classifier("", "psy-qwen",
       "http://127.0.0.1:" + server.getAddress().getPort());
   for (Risk expected : List.of(Risk.NORMAL, Risk.LOW, Risk.LOW, Risk.HIGH, Risk.UNKNOWN,
       Risk.LOW, Risk.UNKNOWN, Risk.LOW, Risk.HIGH, Risk.UNKNOWN)) {
    assertEquals(expected, classifier.classify("测试输入").risk());
   }
  } finally {
   server.stop(0);
  }
 }
}
