package com.example.mental;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import static com.example.mental.Contracts.*;

/** 只在 full-mock 存在；经真实 HTTP 适配器验证检索与 MCP 请求链路。 */
@Profile("full-mock & !production")
@RestController
@RequestMapping("/mock")
public class FullMockController {
 private final AtomicInteger searches=new AtomicInteger();
 private final AtomicInteger calls=new AtomicInteger();
 private final Set<String> accepted=java.util.concurrent.ConcurrentHashMap.newKeySet();

 @PostMapping("/search") public SearchResult search(@RequestBody Search request) {
  searches.incrementAndGet();
  if(request.query().contains("[SEARCH_FAIL]")) throw new IllegalStateException("Simulated retrieval failure");
  if(request.query().contains("[EMPTY]")) return new SearchResult(List.of());
  if(request.query().contains("[RETRY]") && !request.query().startsWith("心理健康 支持与应对 "))
   return new SearchResult(List.of());
  return new SearchResult(List.of(new Hit("mock-doc-1","仅供联调的虚构知识片段。","模拟知识来源",0.95)));
 }

 @PostMapping("/mcp") public ResponseEntity<?> mcp(@RequestBody Map<String,Object> request) {
  String method=String.valueOf(request.get("method"));
  if(method.equals("notifications/initialized")) return ResponseEntity.accepted().build();
  Object id=request.getOrDefault("id",0);
  if(method.equals("initialize")) return ResponseEntity.ok(Map.of("jsonrpc","2.0","id",id,"result",Map.of(
   "protocolVersion","2025-06-18","capabilities",Map.of("tools",Map.of(),
       "experimental",Map.of("riskAlertIdempotency",Map.of())),
   "serverInfo",Map.of("name","mock-risk-server","version","1.0"))));
  if(method.equals("tools/call") && request.get("params") instanceof Map<?,?> params
    && "record_and_notify_risk".equals(params.get("name")) && params.get("arguments") instanceof Map<?,?> args) {
   String eventId=String.valueOf(args.get("eventId"));
   boolean fail=String.valueOf(args.get("sessionId")).startsWith("mock-alert-fail-");
   if (fail || accepted.add(eventId)) calls.incrementAndGet();
   return ResponseEntity.ok(Map.of("jsonrpc","2.0","id",id,"result",Map.of("isError",fail,
    "content",List.of(Map.of("type","text","text",fail?"模拟工具失败":"模拟受理：没有发送邮件")),
    "structuredContent",Map.of("eventId",eventId,"status",fail?"FAILED":"ACCEPTED"))));
  }
  return ResponseEntity.ok(Map.of("jsonrpc","2.0","id",id,"error",Map.of("code",-32601,"message","Unknown tool or method")));
 }

 /** 累计计数用于脚本比较请求前后差值；仅支持单人串行测试。 */
 @GetMapping("/stats") public Map<String,Integer> stats() {
  return Map.of("searches",searches.get(),"toolCalls",calls.get());
 }
}
