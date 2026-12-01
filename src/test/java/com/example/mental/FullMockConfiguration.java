package com.example.mental;

import java.time.Duration;
import java.util.List;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.context.annotation.*;
import reactor.core.publisher.Flux;
import static com.example.mental.Contracts.*;

/** 使用真正的 Spring AI ChatClient，但以确定性模型替代网络推理。 */
@Configuration
@Profile("full-mock & !production")
public class FullMockConfiguration {
 @Bean @Primary RiskClassifier routeFixture() {
  return message -> {
   String text = message.stripLeading();
   if (text.startsWith("[HIGH]")) return new Assessment(Risk.HIGH, Intent.RISK, 1);
   if (text.startsWith("[LOW]")) return new Assessment(Risk.LOW, Intent.RISK, 1);
   if (text.startsWith("[CHAT]")) return new Assessment(Risk.NORMAL, Intent.CHAT, 1);
   if (text.startsWith("[CONSULT]")) return new Assessment(Risk.NORMAL, Intent.CONSULT, 1);
   return new Assessment(Risk.UNKNOWN, Intent.CONSULT, 0);
  };
 }
 @Bean ChatModel mockChatModel() {
  return new ChatModel() {
   private ChatResponse response(String text) {
    return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
   }
   @Override public ChatResponse call(Prompt prompt) {
    return response("[模拟摘要] 用户参与了本地联调。");
   }
   @Override public Flux<ChatResponse> stream(Prompt prompt) {
    String input=prompt.getContents();
    if(input.contains("[GEN_FAIL]")) return Flux.error(new IllegalStateException("Simulated generation failure"));
    // 取消测试专用：收到一个片段后保持打开，避免依赖固定延时抢占窗口。
    if(input.contains("[HOLD]")) return Flux.concat(Flux.just(response("[模拟等待]")),Flux.never());
    // 延迟确保客户端能实际观察到多个流式片段，而非单条完整回复。
    return Flux.just("[模拟生成] ","已收到你的测试消息。", "这不是专业心理建议。")
     .delayElements(Duration.ofMillis(input.contains("[SLOW]")?500:100)).map(this::response);
   }
  };
 }
 @Bean ChatClient.Builder mockChatClientBuilder(ChatModel mockChatModel) {
  return ChatClient.builder(mockChatModel);
 }
}
