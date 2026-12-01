package com.example.mental;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@Profile("mysql-memory")
@RequestMapping("/api/risk-alerts")
final class RiskAlertController {
    private final RiskAlertQueue queue;
    private final String adminToken;
    private final String receiptToken;
    private final String actor;

    RiskAlertController(RiskAlertQueue queue,
                        @Value("${app.alert-admin-token:}") String adminToken,
                        @Value("${app.alert-receipt-token:}") String receiptToken,
                        @Value("${app.alert-admin-actor:local-operator}") String actor) {
        if (!adminToken.isEmpty() && adminToken.equals(receiptToken)) {
            throw new IllegalArgumentException("Risk alert operator and receipt tokens must differ");
        }
        if (!actor.matches("[a-zA-Z0-9._-]{1,80}")) throw new IllegalArgumentException("Invalid risk alert actor");
        this.queue = queue;
        this.adminToken = adminToken;
        this.receiptToken = receiptToken;
        this.actor = actor;
    }

    @GetMapping
    Mono<List<RiskAlertQueue.View>> list(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        authorize(auth, adminToken);
        return query(() -> queue.find(null));
    }

    @GetMapping("/{id}")
    Mono<RiskAlertQueue.View> status(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                                     @PathVariable UUID id) {
        authorize(auth, adminToken);
        return query(() -> queue.find(id.toString()).stream().findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND)));
    }

    @GetMapping("/{id}/audit")
    Mono<List<RiskAlertQueue.Audit>> audit(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                                          @PathVariable UUID id) {
        authorize(auth, adminToken);
        return query(() -> queue.audit(id.toString()));
    }

    @PostMapping("/{id}/retry")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    Mono<Void> retry(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                     @PathVariable UUID id) {
        authorize(auth, adminToken);
        return transition(() -> queue.retry(id.toString(), actor));
    }

    @PostMapping("/{id}/confirm")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    Mono<Void> confirm(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                       @PathVariable UUID id) {
        authorize(auth, adminToken);
        return transition(() -> queue.confirm(id.toString(), actor));
    }

    @PostMapping("/{id}/receipt")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    Mono<Void> receipt(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                       @PathVariable UUID id, @Valid @RequestBody Receipt receipt) {
        authorize(auth, receiptToken);
        return transition(() -> queue.receipt(id.toString(), receipt.receiptId(), "DELIVERED".equals(receipt.status())));
    }

    private static void authorize(String header, String secret) {
        if (secret.length() < 32) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (header == null || !header.startsWith("Bearer ") || !MessageDigest.isEqual(
                secret.getBytes(StandardCharsets.UTF_8), header.substring(7).getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
    }

    private static Mono<Void> transition(DatabaseQuery<Boolean> operation) {
        return query(operation).flatMap(changed -> changed ? Mono.empty()
            : Mono.error(new ResponseStatusException(HttpStatus.CONFLICT)));
    }

    private static <T> Mono<T> query(DatabaseQuery<T> operation) {
        return Mono.fromCallable(() -> {
            try {
                return operation.execute();
            } catch (SQLException e) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private interface DatabaseQuery<T> { T execute() throws SQLException; }

    record Receipt(@NotBlank @Pattern(regexp = "[a-zA-Z0-9._:-]{1,120}") String receiptId,
                   @NotBlank @Pattern(regexp = "DELIVERED|DELIVERY_FAILED") String status) {}
}
