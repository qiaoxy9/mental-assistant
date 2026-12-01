package com.example.mental;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;
import static com.example.mental.Contracts.*;
/** 外部调用统一限制超时；故障不能伪装成风险正常或预警成功。 */
@Configuration
public class Adapters {
 @Value("${app.classifier-read-timeout:15s}")
 private Duration classifierReadTimeout = Duration.ofSeconds(15);
 private volatile int actualPort;
 @org.springframework.context.event.EventListener
 public void serverStarted(org.springframework.boot.web.context.WebServerInitializedEvent event) {
  actualPort=event.getWebServer().getPort();
 }
 private RestClient client(String url) {
  return client(url, Duration.ofSeconds(15));
 }
 private RestClient client(String url, Duration readTimeout) {
  // 随机端口模式配置中端口仍为 0，服务启动后按实际端口回调本机模拟器。
  if(url.startsWith("http://127.0.0.1:0/")) url=url.replace("http://127.0.0.1:0/","http://127.0.0.1:"+actualPort+"/");
  var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
  factory.setConnectTimeout(Duration.ofSeconds(3)); factory.setReadTimeout(readTimeout);
  return RestClient.builder().baseUrl(url).requestFactory(factory).build();
 }
 @Bean RiskClassifier classifier(@Value("${app.classifier-url:}") String url,
     @Value("${app.ollama-classifier-model:}") String model,
     @Value("${spring.ai.ollama.base-url}") String ollamaUrl) {
  if(url.isBlank() && !model.isBlank()) {
   RestClient ollama = client(ollamaUrl, Duration.ofSeconds(120));
   return text -> classifyWithOllama(ollama, model, text);
  }
  return text -> {
   if(url.isBlank()) return new Assessment(Risk.UNKNOWN,Intent.CONSULT,0);
   try {
    JsonNode a=client(url, classifierReadTimeout).post().uri("/classify")
        .body(Map.of("text",text)).retrieve().body(JsonNode.class);
    if (a == null || !a.path("confidence").isNumber()) {
      throw new IllegalStateException("Invalid classification");
    }
    double confidence = a.path("confidence").doubleValue();
    if (!(confidence >= 0 && confidence <= 1)) {
     throw new IllegalStateException("Invalid classification confidence");
    }
    Risk risk = Risk.valueOf(a.path("risk").asText());
    Intent intent = Intent.valueOf(a.path("intent").asText());
    return new Assessment(risk, risk != Risk.NORMAL ? Intent.RISK : intent, confidence);
   } catch(Exception e) { return new Assessment(Risk.UNKNOWN,Intent.RISK,0); }
  };
 }
 @Bean Contracts.IntentRouter intentRouter(
     @Value("${app.intent-model:}") String model,
     @Value("${app.classifier-url:}") String classifierUrl,
     @Value("${app.ollama-classifier-model:}") String riskModel,
     @Value("${spring.ai.ollama.base-url}") String ollamaUrl) throws java.io.IOException {
  if (model.isBlank() || !classifierUrl.isBlank() || riskModel.isBlank()) return null;
  String system = new org.springframework.core.io.ClassPathResource("intent-router.txt")
      .getContentAsString(java.nio.charset.StandardCharsets.UTF_8).strip();
  RestClient ollama = client(ollamaUrl, Duration.ofSeconds(20));
  return text -> {
   String input = text.replaceAll("<\\|(?:im_start|im_end|endoftext)\\|>", "");
   String prompt = "<|im_start|>system\n" + system + "<|im_end|>\n<|im_start|>user\n"
       + input + "<|im_end|>\n<|im_start|>assistant\n";
   try {
    var result = ollama.post().uri("/api/generate").body(Map.of("model", model, "prompt", prompt,
        "raw", true, "stream", false, "options", Map.of("temperature", 0, "seed", 42,
            "num_ctx", 8192, "num_predict", 12, "repeat_penalty", 1,
            "stop", List.of("<|im_end|>", "<|im_start|>", "<|endoftext|>"))))
        .retrieve().body(OllamaClassification.class);
    if (result != null && result.done() && "CHAT".equals(result.response() == null ? "" : result.response().strip())) {
     return Intent.CHAT;
    }
   } catch (RestClientException ignored) {
    // 保守回退到咨询路线。
   }
   return Intent.CONSULT;
  };
 }
 private static final int OLLAMA_CLASSIFIER_MAX_ATTEMPTS = 2;
 private static final Pattern OLLAMA_LABEL = Pattern.compile(
     "(?U)^(?:(?:分类结果|分类|标签|结果)\\s*[:：]\\s*)?"
     + "(?:正常|焦虑|低落|高风险|“(?:正常|焦虑|低落|高风险)”|「(?:正常|焦虑|低落|高风险)」|\"(?:正常|焦虑|低落|高风险)\")"
     + "\\s*[。.!！]?$");
 private static final Pattern OLLAMA_LABEL_VALUE = Pattern.compile("正常|焦虑|低落|高风险");

 private record OllamaClassification(String response, boolean done) {}

 private Assessment classifyWithOllama(RestClient ollama, String model, String text) {
  Assessment unknown = new Assessment(Risk.UNKNOWN, Intent.RISK, 0);
  // Match the Qwen chat template used by the Psy training tokenizer.
  String input = text.replace("<|im_start|>", "").replace("<|im_end|>", "")
      .replace("<|endoftext|>", "");
  String prompt = """
      <|im_start|>system
      You are Qwen, created by Alibaba Cloud. You are a helpful assistant.<|im_end|>
      <|im_start|>user
      分析用户文本情绪，只能输出：正常、焦虑、低落、高风险

      %s<|im_end|>
      <|im_start|>assistant
      """.formatted(input);
  var request = Map.of("model", model, "prompt", prompt, "raw", true, "stream", false);
  for (int attempt = 0; attempt < OLLAMA_CLASSIFIER_MAX_ATTEMPTS; attempt++) {
   try {
    OllamaClassification result = ollama.post().uri("/api/generate")
        .body(request).retrieve().body(OllamaClassification.class);
    if (result == null || !result.done() || result.response() == null || result.response().isBlank()) continue;

    String output = result.response().strip();
    if (!OLLAMA_LABEL.matcher(output).matches()) return unknown;
    var label = OLLAMA_LABEL_VALUE.matcher(output);
    if (!label.find()) return unknown;
    // Ollama returns a label without a calibrated confidence score.
    return switch (label.group()) {
     case "正常" -> new Assessment(Risk.NORMAL, Intent.CONSULT, 0);
     case "焦虑", "低落" -> new Assessment(Risk.LOW, Intent.RISK, 0);
     case "高风险" -> new Assessment(Risk.HIGH, Intent.RISK, 0);
     default -> unknown;
    };
   } catch (ResourceAccessException e) {
    if (Thread.currentThread().isInterrupted()) return unknown;
   } catch (RestClientResponseException e) {
    int status = e.getStatusCode().value();
    if (status != 408 && status != 429 && !e.getStatusCode().is5xxServerError()) return unknown;
   } catch (RestClientException e) {
    return unknown;
   }
  }
  return unknown;
 }
 @Bean KnowledgePort knowledge(@Value("${app.knowledge-url:}") String url) {
  return query -> {
   if(url.isBlank()) return List.of();
   var result=client(url, Duration.ofSeconds(60)).post().uri("/search").body(new Search(query,4)).retrieve()
       .body(JsonNode.class);
   if (result == null || !result.path("hits").isArray()) {
    throw new IllegalStateException("Invalid search response");
   }
   List<Hit> hits = new ArrayList<>();
   for (var item : result.path("hits")) {
    var score = item.path("score");
    String id = item.path("id").textValue();
    String source = item.path("source").textValue();
    String passage = item.path("text").textValue();
    if (id == null || id.isBlank() || source == null || source.isBlank()
        || passage == null || passage.isBlank() || !score.isNumber()) continue;
    double relevance = score.doubleValue();
    if (relevance >= 0.7 && relevance <= 1) hits.add(new Hit(id, passage, source, relevance));
   }
   Set<String> seen = new HashSet<>();
   return hits.stream().sorted(Comparator.comparingDouble(Hit::score).reversed())
       .filter(hit -> seen.add(hit.id())).limit(4).toList();
  };
 }
 @Bean AlertPort alerts(@Value("${app.mcp-url:}") String url,
     @Value("${app.mcp-bearer-token:}") String token, com.fasterxml.jackson.databind.ObjectMapper json) {
  return new AlertPort() {
   @Override public boolean configured() { return !url.isBlank(); }
   @Override public String notifyRisk(String eventId, String sessionId) {
    if (!configured()) return "NOT_CONFIGURED";
    RestClient transport = client(url);
    if (!token.isBlank()) {
     transport = transport.mutate().defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }
    new McpRiskClient(transport, json).notifyRisk(eventId, sessionId);
    return "TOOL_ACCEPTED";
   }
  };
 }
}
