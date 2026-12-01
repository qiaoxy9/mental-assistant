package com.example.mental;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.reactive.context.ReactiveWebServerApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(OutputCaptureExtension.class)
class ProductionAccessTest {
    private static final String ORIGIN = "https://assistant.example.test";
    private static final String ACCOUNT_PASSWORD = "fictional-password-for-test-only";
    private static final String SESSION = "private-session-marker";
    private static final String BODY_SENTINEL = "private-prompt-marker";
    private static final String FAILURE_SENTINEL = "private-provider-error-marker";
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void productionProtectsAccountsLimitsRequestsAndReportsRedactedMetrics(@TempDir Path directory,
                                                                          CapturedOutput output) throws Exception {
        Path accounts = directory.resolve("accounts");
        String hash = new BCryptPasswordEncoder(12).encode(ACCOUNT_PASSWORD);
        Files.writeString(accounts, "alice:" + hash + "\nbob:" + hash + "\n");
        var prompts = new ConcurrentLinkedDeque<String>();
        var unblock = new CountDownLatch(1);
        var upstream = upstream(prompts, unblock);
        int managementPort;
        try (var socket = new ServerSocket(0)) { managementPort = socket.getLocalPort(); }
        String upstreamAddress = "http://127.0.0.1:" + upstream.getAddress().getPort();
        try (var app = new SpringApplicationBuilder(Application.class).profiles("production")
            .run("--server.port=0", "--management.server.port=" + managementPort,
                "--app.public-origin=" + ORIGIN, "--app.accounts-file=" + accounts,
                "--app.require-login=false", "--app.rate.account-streams=1", "--app.rate.login=2",
                "--app.rate.chat=16", "--app.classifier-url=" + upstreamAddress,
                "--spring.ai.ollama.base-url=" + upstreamAddress, "--spring.ai.retry.max-attempts=1")) {
            int port = ((ReactiveWebServerApplicationContext) app).getWebServer().getPort();
            String base = "http://127.0.0.1:" + port;
            String chat = base + "/api/chat/stream";
            assertCode(401, "AUTH_REQUIRED", send(request(chat, "POST", message("unauthorized"), null)));
            assertCode(401, "AUTH_REQUIRED", send(request(base + "/api/%63hat/stream", "POST",
                message("encoded path"), null)));
            assertEquals(404, send(request(base + "/mock/stats", "GET", null, null)).statusCode());
            assertEquals(404, send(request(base + "/api/auth/code", "POST", "{}", null)).statusCode());
            assertEquals(404, send(request(base + "/actuator/prometheus", "GET", null, null)).statusCode());

            var crossOrigin = HttpRequest.newBuilder(URI.create(base + "/api/auth/login"))
                .header("Origin", "https://other.example.test").header("X-App-Request", "1")
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            assertCode(403, "ORIGIN_FORBIDDEN", send(crossOrigin));
            var missingHeader = HttpRequest.newBuilder(URI.create(base + "/api/auth/login"))
                .header("Origin", ORIGIN).POST(HttpRequest.BodyPublishers.noBody()).build();
            assertCode(403, "REQUEST_HEADER_REQUIRED", send(missingHeader));

            String alice = login(base, "alice");
            String bob = login(base, "bob");
            assertEquals("alice", json.readTree(send(request(base + "/api/auth/status", "GET", null, alice))
                .body()).path("username").asText());
            assertTrue(send(request(chat, "POST", message(BODY_SENTINEL), alice)).body().contains("event:done"));
            assertTrue(send(request(chat, "POST", message("bob first"), bob)).body().contains("event:done"));
            assertFalse(prompts.getLast().contains(BODY_SENTINEL));
            assertEquals(200, send(request(base + "/api/sessions/" + SESSION, "DELETE", null, bob)).statusCode());
            assertTrue(send(request(chat, "POST", message("alice followup"), alice)).body().contains("event:done"));
            assertTrue(prompts.getLast().contains(BODY_SENTINEL));

            var hold = http.send(request(chat, "POST", message("HOLD_TEST"), alice),
                HttpResponse.BodyHandlers.ofInputStream());
            try (var body = hold.body()) {
                assertEquals(200, hold.statusCode());
                assertCode(429, "STREAM_LIMITED", send(request(chat, "POST", message("limit"), alice)));
                unblock.countDown();
                assertTrue(new String(body.readAllBytes(), StandardCharsets.UTF_8).contains("event:done"));
            }

            var oversized = HttpRequest.newBuilder(URI.create(chat)).header("Cookie", alice)
                .header("X-App-Request", "1").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(new byte[33000])))
                .build();
            assertCode(413, "BODY_TOO_LARGE", send(oversized));
            assertCode(400, "INVALID_REQUEST", send(request(chat, "POST", message("x".repeat(4001)), alice)));
            var failure = send(request(chat, "POST", message("REAL_ERROR_TEST"), alice));
            assertTrue(failure.body().contains("GENERATION_FAILED"));
            assertFalse(failure.body().contains(FAILURE_SENTINEL));
            assertTrue(send(request(chat, "POST", message("UNKNOWN_TEST"), alice)).body()
                .contains("CLASSIFICATION_UNAVAILABLE"));
            String login = base + "/api/auth/login";
            String bad = "{\"username\":\"unknown\",\"password\":\"never-valid\"}";
            assertCode(401, "INVALID_CREDENTIALS", send(request(login, "POST", bad, null)));
            assertCode(401, "INVALID_CREDENTIALS", send(request(login, "POST", bad, null)));
            assertCode(429, "RATE_LIMITED", send(request(login, "POST", bad, null)));

            var readiness = send(request("http://127.0.0.1:" + managementPort +
                "/actuator/health/readiness", "GET", null, null));
            assertEquals(200, readiness.statusCode());
            assertEquals("UP", json.readTree(readiness.body()).path("status").asText());
            var metrics = send(request("http://127.0.0.1:" + managementPort +
                "/actuator/prometheus", "GET", null, null));
            assertEquals(200, metrics.statusCode());
            assertTrue(metrics.body().contains("mental_chat_first_event_seconds_count"));
            assertTrue(metrics.body().contains("GENERATION_FAILED"));
            assertTrue(metrics.body().contains("CLASSIFICATION_UNAVAILABLE"));
            assertTrue(metrics.body().contains("mental_alert_backlog"));
            assertFalse(metrics.body().contains(SESSION));
            assertEquals(204, send(request(base + "/api/auth/logout", "POST", "{}", alice)).statusCode());
            assertCode(401, "AUTH_REQUIRED", send(request(chat, "POST", message("logged out"), alice)));
            String log = output.getAll();
            assertTrue(log.contains("requestId=" + failure.headers().firstValue("X-Request-ID").orElseThrow()));
            assertFalse(log.contains(BODY_SENTINEL));
            assertFalse(log.contains(FAILURE_SENTINEL));
            assertFalse(log.contains(SESSION));
            assertFalse(log.contains(ACCOUNT_PASSWORD));
        } finally {
            unblock.countDown();
            upstream.stop(0);
        }
    }

    @Test
    void productionRefusesMockProfiles() {
        var env = new MockEnvironment();
        env.setActiveProfiles("production", "full-mock");
        assertThrows(IllegalStateException.class,
            () -> new ProductionSecurity().productionProfileGuard(env).afterSingletonsInstantiated());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "RUN_STORAGE_INTEGRATION", matches = "true")
    void registeredAccountAndNoteSurviveApplicationRestart() throws Exception {
        String alice = "alice-" + java.util.UUID.randomUUID();
        String bob = "bob-" + java.util.UUID.randomUUID();
        try (var app = startWithDatabase()) {
            String base = base(app);
            String register = base + "/api/auth/register";
            assertEquals(201, send(request(register, "POST", credentials(alice), null)).statusCode());
            assertEquals(409, send(request(register, "POST", credentials(alice), null)).statusCode());
            assertEquals(201, send(request(register, "POST", credentials(bob), null)).statusCode());
            String cookie = login(base, alice);
            assertEquals(204, send(request(base + "/api/auth/memory", "POST", "{\"note\":\"喜欢简短回复\"}", cookie)).statusCode());
        }
        try (var app = startWithDatabase()) {
            String base = base(app);
            String aliceCookie = login(base, alice);
            String bobCookie = login(base, bob);
            assertEquals("喜欢简短回复", readNote(base, aliceCookie));
            assertEquals("", readNote(base, bobCookie));
            assertEquals(204, send(request(base + "/api/auth/memory", "POST", "{\"note\":\"\"}", aliceCookie)).statusCode());
            assertEquals("", readNote(base, aliceCookie));
        }
    }

    private static org.springframework.context.ConfigurableApplicationContext startWithDatabase() throws Exception {
        int managementPort;
        try (var socket = new ServerSocket(0)) { managementPort = socket.getLocalPort(); }
        return new SpringApplicationBuilder(Application.class).profiles("production", "mysql-memory")
            .run("--server.port=0", "--management.server.port=" + managementPort,
                "--app.public-origin=" + ORIGIN, "--app.accounts-file=");
    }

    private static String base(org.springframework.context.ConfigurableApplicationContext app) {
        return "http://127.0.0.1:" + ((ReactiveWebServerApplicationContext) app).getWebServer().getPort();
    }

    private String credentials(String username) throws Exception {
        return json.writeValueAsString(new ProductionAuthController.Credentials(username, ACCOUNT_PASSWORD));
    }

    private String readNote(String base, String cookie) throws Exception {
        var response = send(request(base + "/api/auth/memory", "GET", null, cookie));
        assertEquals(200, response.statusCode());
        return json.readTree(response.body()).path("note").asText();
    }

    private String login(String base, String username) throws Exception {
        var response = send(request(base + "/api/auth/login", "POST",
            json.writeValueAsString(new ProductionAuthController.Credentials(username, ACCOUNT_PASSWORD)), null));
        assertEquals(204, response.statusCode());
        String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        String flags = cookie.toLowerCase(Locale.ROOT);
        assertTrue(flags.contains("secure") && flags.contains("httponly") && flags.contains("samesite=strict"));
        assertTrue(cookie.startsWith("__Host-SESSION="));
        return cookie.split(";", 2)[0];
    }

    private void assertCode(int status, String code, HttpResponse<String> response) throws Exception {
        assertEquals(status, response.statusCode());
        assertEquals(code, json.readTree(response.body()).path("code").asText());
        if (status == 429) assertEquals("60", response.headers().firstValue("Retry-After").orElseThrow());
    }

    private static HttpRequest request(String url, String method, String body, String cookie) {
        var builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15))
            .header("X-App-Request", "1").header("Origin", ORIGIN);
        if (cookie != null) builder.header("Cookie", cookie);
        if (body != null) builder.header("Content-Type", "application/json");
        return builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private String message(String text) throws Exception {
        return json.writeValueAsString(new Contracts.Request(SESSION, text));
    }

    private static HttpServer upstream(ConcurrentLinkedDeque<String> prompts, CountDownLatch unblock) throws IOException {
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/classify", exchange -> {
            try (exchange) {
                String input = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String risk = input.contains("UNKNOWN_TEST") ? "UNKNOWN" : "NORMAL";
                respond(exchange, 200, "application/json",
                    "{\"risk\":\"" + risk + "\",\"intent\":\"CHAT\",\"confidence\":0.9}");
            }
        });
        upstream.createContext("/api/chat", exchange -> {
            try (exchange) {
                String input = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                prompts.add(input);
                if (input.contains("REAL_ERROR_TEST")) {
                    respond(exchange, 500, "text/plain", FAILURE_SENTINEL);
                    return;
                }
                if (input.contains("HOLD_TEST")) {
                    try { unblock.await(10, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                respond(exchange, 200, "application/x-ndjson",
                    "{\"model\":\"fixture\",\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"done\":true}\n");
            }
        });
        upstream.start();
        return upstream;
    }

    private static void respond(HttpExchange exchange, int code, String contentType, String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(code, data.length);
        exchange.getResponseBody().write(data);
    }
}
