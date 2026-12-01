package com.example.mental;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import static org.junit.jupiter.api.Assertions.*;

class McpRiskClientTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void negotiatesSessionAndReadsMatchingSseResult() throws Exception {
        var requests = new AtomicInteger();
        var server = start(exchange -> {
            int step = requests.incrementAndGet();
            if (step == 4) {
                assertEquals("DELETE", exchange.getRequestMethod());
                assertHeaders(exchange);
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            var request = json.readTree(exchange.getRequestBody());
            switch (step) {
                case 1 -> {
                    assertEquals("initialize", request.path("method").asText());
                    exchange.getResponseHeaders().set("Mcp-Session-Id", "test-session");
                    respond(exchange, "application/json", """
                        {"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18",
                         "capabilities":{"tools":{},"experimental":{"riskAlertIdempotency":{}}},
                         "serverInfo":{"name":"test","version":"1"}}}
                        """);
                }
                case 2 -> {
                    assertHeaders(exchange);
                    assertEquals("notifications/initialized", request.path("method").asText());
                    exchange.sendResponseHeaders(202, -1);
                }
                case 3 -> {
                    assertHeaders(exchange);
                    assertEquals("record_and_notify_risk", request.path("params").path("name").asText());
                    assertEquals("event-1", request.path("params").path("arguments").path("eventId").asText());
                    respond(exchange, "text/event-stream", """
                        : heartbeat

                        data: {"jsonrpc":"2.0","method":"notifications/message"}

                        data: {"jsonrpc":"2.0","id":2,"result":{
                        data: "isError":false,"content":[],"structuredContent":{"eventId":"event-1","status":"ACCEPTED"}}}

                        """.replace("\n","\r\n"));
                }
                default -> fail("Unexpected request");
            }
        });
        try {
            client(server).notifyRisk("event-1", "opaque");
            assertEquals(4, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsUnnegotiatedIdempotencyBeforeCallingTool() throws Exception {
        var requests = new AtomicInteger();
        var server = start(exchange -> {
            requests.incrementAndGet();
            respond(exchange, "application/json", """
                {"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18",
                 "capabilities":{"tools":{}},"serverInfo":{"name":"test","version":"1"}}}
                """);
        });
        try {
            assertThrows(IllegalStateException.class, () -> client(server).notifyRisk("event-1", "opaque"));
            assertEquals(1, requests.get());
        } finally {
            server.stop(0);
        }
    }

    private McpRiskClient client(HttpServer server) {
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setReadTimeout(2000);
        return new McpRiskClient(RestClient.builder().requestFactory(factory)
            .baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/mcp").build(), json);
    }

    private static HttpServer start(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) { handler.handle(exchange); }
        });
        server.start();
        return server;
    }

    private static void assertHeaders(HttpExchange exchange) {
        assertEquals("2025-06-18", exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"));
        assertEquals("test-session", exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
    }

    private static void respond(HttpExchange exchange, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
