package com.example.mental;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebSession;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@Profile("production")
@RequestMapping("/api/auth")
final class ProductionAuthController {
    static final String ACCOUNT = "productionAccount";
    static final String REGISTERED = "registeredAccount";
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(12);
    private final Map<String, String> accounts;
    private final String dummyHash;
    private final RequestQuotas quotas;
    private final ApiRejections rejections;
    private final AccountStore store;

    ProductionAuthController(@Value("${app.accounts-file:}") String file, RequestQuotas quotas,
                             ApiRejections rejections, org.springframework.beans.factory.ObjectProvider<AccountStore> stores) {
        this.store = stores.getIfAvailable();
        this.accounts = file.isBlank() && store != null ? Map.of() : readAccounts(file);
        this.dummyHash = accounts.values().stream().findFirst()
            .orElseGet(() -> encoder.encode(java.util.UUID.randomUUID().toString()));
        this.quotas = quotas;
        this.rejections = rejections;
    }

    record Credentials(String username, String password) {}

    @GetMapping("/status")
    Map<String, Object> status(WebSession session) {
        String username = session.getAttribute(ACCOUNT);
        return Map.of("required", true, "loggedIn", username != null, "mode", "password",
            "username", username == null ? "" : username, "registration", store != null,
            "memory", Boolean.TRUE.equals(session.getAttribute(REGISTERED)));
    }

    @PostMapping("/login")
    Mono<Void> login(@RequestBody Credentials input, WebSession session, ServerWebExchange exchange) {
        String username = input.username();
        String password = input.password();
        if (username == null || !username.matches("[a-z0-9][a-z0-9._-]{0,63}")
            || password == null || password.isBlank() || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            return rejections.reject(exchange, HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS");
        }
        if (!quotas.loginAccount(username)) {
            return rejections.reject(exchange, HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED");
        }
        return database(() -> {
            String hash = accounts.get(username);
            boolean registered = hash == null && store != null;
            if (registered) hash = store.passwordHash(username);
            boolean valid = encoder.matches(password, hash == null ? dummyHash : hash) && hash != null;
            return new Login(valid, registered);
        }).flatMap(login -> {
                if (!login.valid()) return rejections.reject(exchange, HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS");
                return session.changeSessionId().then(Mono.fromRunnable(() -> {
                    session.setMaxIdleTime(Duration.ofMinutes(30));
                    session.getAttributes().put(ACCOUNT, username);
                    session.getAttributes().put(REGISTERED, login.registered());
                    exchange.getResponse().setStatusCode(HttpStatus.NO_CONTENT);
                }));
            });
    }

    private record Login(boolean valid, boolean registered) {}
    record MemoryNote(String note) {}

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    Mono<Void> register(@RequestBody Credentials input) {
        if (store == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (input.username() == null || !input.username().matches("[a-z0-9][a-z0-9._-]{0,63}")
            || input.password() == null || input.password().isBlank() || input.password().length() < 12
            || input.password().getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (!quotas.loginAccount(input.username())) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        return database(() -> !accounts.containsKey(input.username())
            && store.register(input.username(), encoder.encode(input.password()))).flatMap(created -> created
                ? Mono.empty() : Mono.error(new ResponseStatusException(HttpStatus.CONFLICT)));
    }

    @GetMapping("/memory")
    Mono<MemoryNote> readMemory(WebSession session) {
        String username = memoryOwner(session);
        return database(() -> new MemoryNote(store.note(username)));
    }

    @PostMapping("/memory")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    Mono<Void> saveMemory(@RequestBody MemoryNote input, WebSession session) {
        String username = memoryOwner(session);
        if (input.note() == null || input.note().length() > 1000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return database(() -> store.saveNote(username, input.note().strip())).then();
    }

    private String memoryOwner(WebSession session) {
        String username = session.getAttribute(ACCOUNT);
        if (username == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (store == null || !Boolean.TRUE.equals(session.getAttribute(REGISTERED))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return username;
    }

    private static <T> Mono<T> database(java.util.concurrent.Callable<T> action) {
        return Mono.fromCallable(action).subscribeOn(Schedulers.boundedElastic())
            .onErrorMap(java.sql.SQLException.class, e -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    Mono<Void> logout(WebSession session) {
        return session.invalidate();
    }

    private static Map<String, String> readAccounts(String file) {
        Map<String, String> accounts = new HashMap<>();
        try {
            Path path = Path.of(file);
            if (!Files.isRegularFile(path) || Files.size(path) > 1_048_576) throw invalidAccounts();
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] fields = line.split(":", -1);
                if (fields.length != 2 || !fields[0].matches("[a-z0-9][a-z0-9._-]{0,63}")
                    || !fields[1].matches("\\$2[aby]\\$12\\$[./A-Za-z0-9]{53}")
                    || accounts.putIfAbsent(fields[0], fields[1]) != null) throw invalidAccounts();
            }
        } catch (IOException | java.nio.file.InvalidPathException e) {
            throw invalidAccounts();
        }
        if (accounts.isEmpty()) throw invalidAccounts();
        return Map.copyOf(accounts);
    }

    private static IllegalStateException invalidAccounts() {
        return new IllegalStateException("Invalid or empty production accounts file");
    }
}
