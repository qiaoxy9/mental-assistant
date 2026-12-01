package com.example.mental;

import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import static com.example.mental.ApiProtocol.*;

/** 不输出异常消息、堆栈、会话 ID、请求正文或第三方响应。 */
@RestControllerAdvice(assignableTypes=ChatController.class)
public class ApiErrors {
 private final RuntimeMetrics metrics;
 public ApiErrors(RuntimeMetrics metrics) { this.metrics=metrics; }
 static void log(String id,String code,Throwable error) {
  LoggerFactory.getLogger(ApiErrors.class).warn("requestId={} code={} exceptionType={}",
   id,code,error==null?"none":error.getClass().getSimpleName());
 }
 static String code(Throwable e) {
  if(e instanceof ApiException a) return a.code;
  if(e instanceof org.springframework.web.server.ServerWebInputException) return "INVALID_REQUEST";
  return "INTERNAL_ERROR";
 }
 @ExceptionHandler(Exception.class)
 public ResponseEntity<Envelope> handle(Exception e,ServerWebExchange exchange) {
  String code=code(e); String id=exchange.getAttribute(RequestIdFilter.KEY);
  metrics.failure(code);
  log(id,code,e);
  int status=switch(code) {
   case "INVALID_REQUEST" -> 400;
   case "SESSION_BUSY" -> 409;
   case "SESSION_CAPACITY" -> 503;
   default -> 500;
  };
  return ResponseEntity.status(status).body(new Envelope(id,"error",code,new Failure("请求未完成，请检查输入或稍后重试")));
 }
}
