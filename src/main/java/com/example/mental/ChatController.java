package com.example.mental;
import jakarta.validation.Valid;
import org.springframework.http.*;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import static com.example.mental.Contracts.*;
import static com.example.mental.ApiProtocol.*;
import org.springframework.web.server.ServerWebExchange;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
@RestController
@RequestMapping("/api")
public class ChatController {
 private final ConversationService service;
 private final RuntimeMetrics metrics;
 public ChatController(ConversationService service, RuntimeMetrics metrics) {
  this.service=service;
  this.metrics=metrics;
 }
 /** POST SSE 可使用 fetch 读取；每个事件 data 都是 JSON。错误不暴露内部异常。 */
 @PostMapping(value="/chat/stream",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
 public Flux<ServerSentEvent<Envelope>> stream(@Valid @RequestBody Request request, ServerWebExchange exchange) {
  String id=exchange.getAttribute(RequestIdFilter.KEY);
  long started=exchange.getAttributeOrDefault(RequestIdFilter.START_NANOS,System.nanoTime());
  var first=new AtomicBoolean();
  return exchange.getSession().flatMapMany(session -> service.stream(
      new Request(ChatLoginFilter.scopedId(exchange, request.sessionId()), request.message()),
      Boolean.TRUE.equals(session.getAttribute(ProductionAuthController.REGISTERED))
          ? session.getAttribute(ProductionAuthController.ACCOUNT) : null)).map(e -> {
   String code=switch(e.type()) {
    case "assessment" -> ((Assessment)e.data()).risk()==Risk.UNKNOWN?"CLASSIFICATION_UNAVAILABLE":"OK";
    case "retrieval" -> "RETRIEVAL_UNAVAILABLE";
    case "memory" -> "MEMORY_UNAVAILABLE";
    case "response_degraded" -> String.valueOf(e.data());
    case "alert" -> switch(((AlertStatus)e.data()).status()) {
     case "NOT_CONFIGURED" -> "ALERT_NOT_CONFIGURED";
     case "FAILED_REQUIRES_REVIEW" -> "ALERT_FAILED";
     case "ALERT_QUEUE_REQUIRED", "ALERT_QUEUE_UNAVAILABLE" -> ((AlertStatus)e.data()).status();
     default -> "OK";
    };
    default -> "OK";
   };
   if(!code.equals("OK")) {
    metrics.failure(code);
    ApiErrors.log(id,code,null);
   }
   Object payload=e.data() instanceof String text ? Map.of(e.type().equals("token")?"text":"status",text) : e.data();
   return ServerSentEvent.builder(new Envelope(id,e.type(),code,payload)).event(e.type()).build();
  }).onErrorResume(e -> {
   String code=ApiErrors.code(e); metrics.failure(code); ApiErrors.log(id,code,e);
   return Flux.just(ServerSentEvent.builder(new Envelope(id,"error",code,new Failure("请求未完成，请稍后重试"))).event("error").build());
  }).doOnNext(event -> {
   if (first.compareAndSet(false,true)) metrics.firstEvent(started);
  });
 }
 @DeleteMapping("/sessions/{id}")
 public Mono<Void> clear(@PathVariable String id, ServerWebExchange exchange) {
  return Mono.<Void>fromRunnable(() -> service.clear(ChatLoginFilter.scopedId(exchange, id))).subscribeOn(Schedulers.boundedElastic());
 }
}

