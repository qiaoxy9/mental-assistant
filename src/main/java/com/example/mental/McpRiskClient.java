package com.example.mental;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

final class McpRiskClient {
    private static final String REQUESTED_VERSION = "2025-11-25";
    private static final Set<String> VERSIONS = Set.of(REQUESTED_VERSION, "2025-06-18");
    private static final MediaType SSE = MediaType.TEXT_EVENT_STREAM;
    private static final int RESPONSE_LIMIT = 64 * 1024;
    private final RestClient client;
    private final ObjectMapper json;

    McpRiskClient(RestClient client, ObjectMapper json) {
        this.client = client;
        this.json = json;
    }

    void notifyRisk(String eventId, String sessionId) {
        var initial = post("", "").body(Map.of("jsonrpc", "2.0", "id", 1, "method", "initialize",
            "params", Map.of("protocolVersion", REQUESTED_VERSION, "capabilities", Map.of(),
                "clientInfo", Map.of("name", "mental-assistant", "version", "0.1.0"))))
            .exchange((request, response) -> {
                checkHttp(response.getStatusCode().is2xxSuccessful());
                String session = response.getHeaders().getFirst("Mcp-Session-Id");
                if (session != null && !session.matches("[!-~]{1,256}")) throw invalid();
                return new Initialization(result(response, 1), session == null ? "" : session);
            });
        if (initial == null) throw invalid();
        JsonNode info = initial.result();
        String protocol = info.path("protocolVersion").asText();
        if (!VERSIONS.contains(protocol) || !info.path("serverInfo").path("name").isTextual()
            || !info.path("serverInfo").path("version").isTextual() || !info.path("capabilities").path("tools").isObject()
            || !info.path("capabilities").path("experimental").path("riskAlertIdempotency").isObject()) {
            throw invalid();
        }
        try {
            post(protocol, initial.session()).body(Map.of("jsonrpc", "2.0", "method", "notifications/initialized"))
                .exchange((request, response) -> {
                    if (response.getStatusCode().value() != 202) throw invalid();
                    return null;
                });
            JsonNode outcome = post(protocol, initial.session())
                .body(Map.of("jsonrpc", "2.0", "id", 2, "method", "tools/call", "params",
                    Map.of("name", "record_and_notify_risk", "arguments",
                        Map.of("eventId", eventId, "sessionId", sessionId))))
                .exchange((request, response) -> {
                    checkHttp(response.getStatusCode().is2xxSuccessful());
                    return result(response, 2);
                });
            if (outcome == null || !outcome.path("content").isArray()
                || (outcome.has("isError") && !outcome.path("isError").isBoolean())) throw invalid();
            if (outcome.path("isError").asBoolean()) throw new Failure("MCP_TOOL_REJECTED");
            JsonNode ack = outcome.path("structuredContent");
            if (!eventId.equals(ack.path("eventId").asText()) || !"ACCEPTED".equals(ack.path("status").asText())) {
                throw invalid();
            }
        } finally {
            if (!initial.session().isEmpty()) {
                try {
                    client.delete().header("MCP-Protocol-Version", protocol)
                        .header("Mcp-Session-Id", initial.session())
                        .exchange((request, response) -> null);
                } catch (RuntimeException ignored) {
                    // Session cleanup cannot undo an accepted notification.
                }
            }
        }
    }

    private RestClient.RequestBodySpec post(String protocol, String session) {
        var request = client.post().accept(MediaType.APPLICATION_JSON, SSE).contentType(MediaType.APPLICATION_JSON);
        if (!protocol.isEmpty()) request.header("MCP-Protocol-Version", protocol);
        if (!session.isEmpty()) request.header("Mcp-Session-Id", session);
        return request;
    }

    private JsonNode result(org.springframework.http.client.ClientHttpResponse response, int id) throws IOException {
        MediaType type = response.getHeaders().getContentType();
        JsonNode message;
        if (type != null && SSE.isCompatibleWith(type)) {
            message = readSse(response.getBody(), id);
        } else if (type != null && MediaType.APPLICATION_JSON.isCompatibleWith(type)) {
            message = json.readTree(readJson(response.getBody()));
        } else {
            throw invalid();
        }
        if (message == null || !"2.0".equals(message.path("jsonrpc").asText())
            || !message.path("id").isIntegralNumber() || !message.path("id").canConvertToInt()
            || message.path("id").asInt() != id
            || message.has("error") || !message.path("result").isObject()) throw invalid();
        return message.path("result");
    }

    private JsonNode readSse(InputStream input, int id) throws IOException {
        var line = new java.io.ByteArrayOutputStream();
        var data = new StringBuilder();
        var buffered = new java.io.BufferedInputStream(input);
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        boolean previousCr = false;
        for (int count = 0; count < RESPONSE_LIMIT && System.nanoTime() - deadline < 0; count++) {
            int next = buffered.read();
            if (next == -1) break;
            boolean partOfCrlf = previousCr && next == '\n';
            previousCr = next == '\r';
            if (partOfCrlf) continue;
            if (next != '\n' && next != '\r') {
                line.write(next);
                continue;
            }
            String field = line.toString(StandardCharsets.UTF_8);
            line.reset();
            if (field.startsWith("data:")) {
                String value = field.substring(5);
                if (value.startsWith(" ")) value = value.substring(1);
                data.append(value).append('\n');
            }
            if (field.isEmpty() && !data.isEmpty()) {
                JsonNode frame = json.readTree(data.toString());
                data.setLength(0);
                if (frame != null && frame.path("id").isIntegralNumber()
                    && frame.path("id").canConvertToInt() && frame.path("id").asInt() == id) {
                    return frame;
                }
            }
        }
        throw invalid();
    }

    private static byte[] readJson(InputStream input) throws IOException {
        var result = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() - deadline < 0) {
            int count = input.read(buffer);
            if (count == -1) return result.toByteArray();
            if (result.size() + count > RESPONSE_LIMIT) throw invalid();
            result.write(buffer, 0, count);
        }
        throw invalid();
    }

    private static void checkHttp(boolean success) {
        if (!success) throw new Failure("MCP_HTTP_FAILURE");
    }

    private static Failure invalid() {
        return new Failure("MCP_INVALID_RESPONSE");
    }

    static final class Failure extends IllegalStateException {
        Failure(String code) { super(code); }
    }

    private record Initialization(JsonNode result, String session) {}
}
