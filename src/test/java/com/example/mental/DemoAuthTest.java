package com.example.mental;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.require-login=true")
@ActiveProfiles("full-mock")
@ExtendWith(OutputCaptureExtension.class)
class DemoAuthTest {
    @LocalServerPort int port;
    private final HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

    @Test
    void simulatedCodeGrantsAccessOnceAndLogoutRevokesIt(CapturedOutput output) throws Exception {
        String chat = "{\"sessionId\":\"demo\",\"message\":\"[CHAT] 你好\"}";
        String phone = "\"phone\":\"13800001234\"";
        assertEquals(401, post("/api/chat/stream", chat).statusCode());
        assertEquals(400, post("/api/auth/code", "{\"phone\":\"123\"}").statusCode());
        var issue = post("/api/auth/code", "{" + phone + "}");
        assertEquals(204, issue.statusCode());
        assertTrue(issue.body().isEmpty());
        assertEquals(429, post("/api/auth/code", "{" + phone + "}").statusCode());
        var match = Pattern.compile("手机号尾号 1234）：([0-9]{4})").matcher(output.getOut());
        assertTrue(match.find());
        String code = match.group(1);
        String login = "{" + phone + ",\"code\":\"" + code + "\"}";
        String wrong = code.equals("0000") ? "0001" : "0000";
        assertEquals(401, post("/api/auth/login", "{" + phone + ",\"code\":\"" + wrong + "\"}").statusCode());
        assertEquals(204, post("/api/auth/login", login).statusCode());
        assertEquals(401, post("/api/auth/login", login).statusCode());
        var response = post("/api/chat/stream", chat);
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("event:done"));
        assertEquals(204, post("/api/auth/logout", "{}").statusCode());
        assertEquals(401, post("/api/chat/stream", chat).statusCode());
    }

    private HttpResponse<String> post(String path, String json) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(java.time.Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
