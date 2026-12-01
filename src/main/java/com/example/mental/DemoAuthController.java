package com.example.mental;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.WebSession;
import reactor.core.publisher.Mono;

@RestController
@org.springframework.context.annotation.Profile("!production")
@RequestMapping("/api/auth")
class DemoAuthController {
    static final String PHONE = "authenticatedPhone";
    private static final String CHALLENGE = "demoLoginChallenge";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(DemoAuthController.class);

    private final boolean required;

    DemoAuthController(@Value("${app.require-login:true}") boolean required) {
        this.required = required;
    }

    record Credentials(String phone, String code) {}
    private record Challenge(String phone, String code, Instant issued, int remaining) {}

    @GetMapping("/status")
    Map<String, Object> status(WebSession session) {
        String phone = session.getAttribute(PHONE);
        return Map.of("required", required, "loggedIn", phone != null, "phone", phone == null ? "" : phone);
    }

    @PostMapping("/code")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void issue(@RequestBody Credentials input, WebSession session) {
        if (input.phone() == null || !input.phone().matches("[0-9]{11}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        synchronized (session) {
            Challenge previous = session.getAttribute(CHALLENGE);
            Instant now = Instant.now();
            if (previous != null && now.isBefore(previous.issued().plusSeconds(30))) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
            }
            String code = String.format(Locale.ROOT, "%04d", RANDOM.nextInt(10000));
            session.getAttributes().put(CHALLENGE, new Challenge(input.phone(), code, now, 5));
            LOG.info("登录验证码（手机号尾号 {}）：{}", input.phone().substring(7), code);
        }
    }

    @PostMapping("/login")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    Mono<Void> login(@RequestBody Credentials input, WebSession session) {
        synchronized (session) {
            Challenge challenge = session.getAttribute(CHALLENGE);
            if (challenge == null || challenge.remaining() == 0
                    || !Instant.now().isBefore(challenge.issued().plusSeconds(300))) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            }
            if (!challenge.phone().equals(input.phone()) || !challenge.code().equals(input.code())) {
                session.getAttributes().put(CHALLENGE, new Challenge(challenge.phone(),
                        challenge.code(), challenge.issued(), challenge.remaining() - 1));
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
            }
            session.getAttributes().remove(CHALLENGE);
        }
        return session.changeSessionId().then(Mono.fromRunnable(
                () -> session.getAttributes().put(PHONE, input.phone())));
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    Mono<Void> logout(WebSession session) {
        return session.invalidate();
    }
}
