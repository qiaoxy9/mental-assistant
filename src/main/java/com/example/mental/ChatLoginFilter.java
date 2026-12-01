package com.example.mental;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.HexFormat;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@org.springframework.core.annotation.Order(-800)
class ChatLoginFilter implements WebFilter {
    static final String ACCOUNT = "mental.account";
    private final boolean required;
    private final boolean production;
    private final ApiRejections rejections;

    ChatLoginFilter(@Value("${app.require-login:true}") boolean required,
                    org.springframework.core.env.Environment environment, ApiRejections rejections) {
        this.production = environment.matchesProfiles("production");
        this.required = production || required;
        this.rejections = rejections;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = ApiPaths.decoded(exchange);
        if (!required || !ApiPaths.conversation(path)) {
            return chain.filter(exchange);
        }
        return exchange.getSession().flatMap(session -> {
            String account = session.getAttribute(production ? ProductionAuthController.ACCOUNT : DemoAuthController.PHONE);
            if (account == null) {
                if (production) return rejections.reject(exchange, HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED");
                exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
                return exchange.getResponse().setComplete();
            }
            exchange.getAttributes().put(ACCOUNT, production ? "production:" + account : account);
            return chain.filter(exchange);
        });
    }

    static String scopedId(ServerWebExchange exchange, String id) {
        String account = exchange.getAttribute(ACCOUNT);
        if (account == null) return id;
        byte[] key = (account + ":" + id).getBytes(StandardCharsets.UTF_8);
        if (account.startsWith("production:")) {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key));
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 unavailable", e);
            }
        }
        return UUID.nameUUIDFromBytes(key).toString();
    }
}
