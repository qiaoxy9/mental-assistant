package com.example.mental;

/** SSE 和非流式 HTTP 错误共用的 JSON 信封。code=OK 表示正常事件。 */
public final class ApiProtocol {
 private ApiProtocol() {}
 public record Envelope(String requestId, String type, String code, Object payload) {}
 public record Failure(String message) {}
 public static class ApiException extends RuntimeException {
  public final String code;
  public ApiException(String code) { super(code); this.code=code; }
 }
}
