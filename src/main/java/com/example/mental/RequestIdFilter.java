package com.example.mental;

import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.server.*;
import reactor.core.publisher.Mono;

/** 总是生成服务端 ID，不信任客户端可注入日志的请求头。 */
@Component
@org.springframework.core.annotation.Order(-1000)
public class RequestIdFilter implements WebFilter {
 public static final String KEY="mental.requestId";
 static final String START_NANOS="mental.startNanos";
 @Override public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
  String id=UUID.randomUUID().toString();
  exchange.getAttributes().put(KEY,id);
  exchange.getAttributes().put(START_NANOS,System.nanoTime());
  exchange.getResponse().getHeaders().set("X-Request-ID",id);
  return chain.filter(exchange);
 }
}
