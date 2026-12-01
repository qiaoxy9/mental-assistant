package com.example.mental;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.reactive.context.ReactiveWebServerApplicationContext;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "RUN_ALERT_INTEGRATION", matches = "true")
class RiskAlertIntegrationTest {
    @Test
    void preservesEventsAcrossWorkersAndProtectsOperatorAndReceiptActions() throws Exception {
        String operator = java.util.UUID.randomUUID().toString();
        String provider = java.util.UUID.randomUUID().toString();
        var http = HttpClient.newHttpClient();
        String event;
        try (var first = start(operator, provider)) {
            var request = HttpRequest.newBuilder(URI.create(base(first) + "/api/chat/stream"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"sessionId\":\"test-only\",\"message\":\"[HIGH] virtual test fixture\"}"))
                .build();
            var reply = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, reply.statusCode());
            event = null;
            try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                    reply.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                var mapper = first.getBean(com.fasterxml.jackson.databind.ObjectMapper.class);
                for (String line; (line = reader.readLine()) != null;) {
                    if (!line.startsWith("data:")) continue;
                    var frame = mapper.readTree(line.substring(5));
                    if ("alert".equals(frame.path("type").asText())) {
                        assertEquals("PENDING", frame.path("payload").path("status").asText());
                        event = frame.path("payload").path("eventId").asText();
                        break;
                    }
                }
            }
            assertNotNull(event);
            assertEquals("PENDING", first.getBean(RiskAlertQueue.class).find(event).getFirst().status());
        }
        try (var context = start(operator, provider)) {
            String base = base(context);
            var pool = context.getBean(DataSource.class);
            var queue = context.getBean(RiskAlertQueue.class);
            context.getBean(ConversationService.class).clear("test-only");
            assertEquals("PENDING", queue.find(event).getFirst().status());
            String endpoint = base + "/api/risk-alerts/" + event;
            assertEquals(401, send(http, endpoint, "GET", null, null).statusCode());
            assertEquals(401, send(http, endpoint, "GET", provider, null).statusCode());
            assertEquals(200, send(http, endpoint, "GET", operator, null).statusCode());

            // The remote provider accepts the first call but the client loses its acknowledgement.
            // Its idempotency store, unlike either invocation of the worker, is shared.
            Set<String> notifications = new HashSet<>();
            var calls = new AtomicInteger();
            Contracts.AlertPort remote = (id, ref) -> {
                assertNotEquals("test-only", ref);
                notifications.add(id);
                if (calls.incrementAndGet() == 1) throw new IllegalStateException("ack lost");
                return "TOOL_ACCEPTED";
            };
            new RiskAlertQueue(pool, remote).dispatch();
            assertEquals("PENDING", queue.find(event).getFirst().status());
            assertEquals(1, queue.find(event).getFirst().attempts());
            // Simulate a crash after leasing but before finishing the attempt.
            try (var connection = pool.getConnection();
                 var statement = connection.prepareStatement("""
                     UPDATE risk_alert_outbox SET status='SENDING', lease_id=UUID(),
                         due_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE event_id=?
                     """)) {
                statement.setString(1, event);
                statement.executeUpdate();
            }
            new RiskAlertQueue(pool, remote).dispatch();
            assertEquals(Set.of(event), notifications);
            assertEquals(2, calls.get());
            assertEquals("TOOL_ACCEPTED", queue.find(event).getFirst().status());
            assertNull(queue.find(event).getFirst().receiptStatus());
            String receipt = "{\"receiptId\":\"simulated-delivery-1\",\"status\":\"DELIVERED\"}";
            assertEquals(401, send(http, endpoint + "/receipt", "POST", operator, receipt).statusCode());
            assertEquals(204, send(http, endpoint + "/receipt", "POST", provider, receipt).statusCode());
            assertEquals(204, send(http, endpoint + "/receipt", "POST", provider, receipt).statusCode());
            assertEquals("DELIVERED", queue.find(event).getFirst().status());
            assertEquals(1, queue.audit(event).size());

            String dead = queue.enqueue().eventId();
            var failing = new RiskAlertQueue(pool, (id, ref) -> { throw new IllegalStateException("unavailable"); });
            for (int attempt = 0; attempt < 5; attempt++) {
                dueNow(pool, dead);
                failing.dispatch();
            }
            assertEquals("DEAD", queue.find(dead).getFirst().status());
            String deadEndpoint = base + "/api/risk-alerts/" + dead;
            assertEquals(204, send(http, deadEndpoint + "/retry", "POST", operator, null).statusCode());
            assertEquals("PENDING", queue.find(dead).getFirst().status());
            queue.dispatch();
            assertEquals("TOOL_ACCEPTED", queue.find(dead).getFirst().status());
            var backlog = context.getBean(io.micrometer.core.instrument.MeterRegistry.class)
                .get("mental.alert.backlog").gauge();
            assertEquals(1.0, backlog.value());
            queue.dispatch();
            assertEquals(0.0, backlog.value());
            assertEquals(200, send(http, base + "/actuator/health/readiness", "GET", null, null).statusCode());
            String failedReceipt = "{\"receiptId\":\"simulated-failure-1\",\"status\":\"DELIVERY_FAILED\"}";
            assertEquals(204, send(http, deadEndpoint + "/receipt", "POST", provider, failedReceipt).statusCode());
            assertEquals("DELIVERY_FAILED", queue.find(dead).getFirst().status());
            assertEquals(204, send(http, deadEndpoint + "/confirm", "POST", operator, null).statusCode());
            assertEquals("MANUALLY_CONFIRMED", queue.find(dead).getFirst().status());
            assertEquals("DELIVERY_FAILED", queue.find(dead).getFirst().receiptStatus());
            assertEquals(java.util.List.of("CONFIRM", "DELIVERY_FAILED", "RETRY"),
                queue.audit(dead).stream().map(RiskAlertQueue.Audit::action).toList());
        }
    }

    private static org.springframework.context.ConfigurableApplicationContext start(String operator, String provider) {
        return new SpringApplicationBuilder(Application.class).profiles("full-mock", "mysql-memory")
            .run("--server.port=0", "--app.alert-poll-interval=1h",
                 "--app.alert-admin-token=" + operator, "--app.alert-receipt-token=" + provider);
    }

    private static String base(org.springframework.context.ConfigurableApplicationContext context) {
        int port = ((ReactiveWebServerApplicationContext) context).getWebServer().getPort();
        return "http://127.0.0.1:" + port;
    }

    private static void dueNow(DataSource pool, String id) throws Exception {
        try (var connection = pool.getConnection();
             var statement = connection.prepareStatement("""
                 UPDATE risk_alert_outbox SET due_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE event_id=?
                 """)) {
            statement.setString(1, id);
            statement.executeUpdate();
        }
    }

    private static HttpResponse<String> send(HttpClient http, String url, String method,
                                              String token, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json");
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
