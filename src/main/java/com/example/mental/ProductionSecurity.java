package com.example.mental;

import java.net.URI;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.session.CookieWebSessionIdResolver;
import org.springframework.web.server.session.WebSessionIdResolver;

@Configuration
@Profile("production")
class ProductionSecurity {
    static final String REQUEST_HEADER = "X-App-Request";

    @Bean
    SmartInitializingSingleton productionProfileGuard(Environment environment) {
        return () -> {
            if (environment.matchesProfiles("full-mock")) {
                throw new IllegalStateException("Production cannot use mock profiles");
            }
            if (!"ollama".equals(environment.getProperty("spring.ai.model.chat"))) {
                throw new IllegalStateException("Production requires Ollama for chat generation");
            }
            String address = environment.getProperty("server.address");
            String management = environment.getProperty("management.server.address");
            int httpPort = environment.getProperty("server.port", Integer.class, 8080);
            int metricsPort = environment.getProperty("management.server.port", Integer.class, 9091);
            if (!"127.0.0.1".equals(address) || !"127.0.0.1".equals(management)
                || httpPort == metricsPort) {
                throw new IllegalStateException("Production and management require separate loopback listeners");
            }
        };
    }

    @Bean
    WebSessionIdResolver webSessionIdResolver() {
        var cookies = new CookieWebSessionIdResolver();
        cookies.setCookieName("__Host-SESSION");
        cookies.addCookieInitializer(cookie -> cookie.path("/").secure(true).httpOnly(true).sameSite("Strict"));
        return cookies;
    }

    @Bean
    @Order(-900)
    WebFilter productionOriginFilter(@Value("${app.public-origin}") String origin, ApiRejections rejections,
                                     RequestQuotas quotas) {
        URI publicOrigin = URI.create(origin);
        if (!"https".equals(publicOrigin.getScheme()) || publicOrigin.getHost() == null
            || publicOrigin.getRawUserInfo() != null || !publicOrigin.getRawPath().isEmpty()
            || publicOrigin.getRawQuery() != null || publicOrigin.getRawFragment() != null) {
            throw new IllegalArgumentException("APP_PUBLIC_ORIGIN must be an HTTPS origin without a path");
        }
        return (exchange, chain) -> {
            var response = exchange.getResponse().getHeaders();
            response.set("Content-Security-Policy",
                "default-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'");
            response.set("X-Content-Type-Options", "nosniff");
            response.set("Referrer-Policy", "no-referrer");
            response.set("Strict-Transport-Security", "max-age=31536000");
            String path = ApiPaths.decoded(exchange);
            if (!path.startsWith("/api/")) return chain.filter(exchange);
            response.setCacheControl("no-store");
            var request = exchange.getRequest();
            var headers = request.getHeaders();
            var origins = headers.get("Origin");
            String fetchSite = headers.getFirst("Sec-Fetch-Site");
            if (origins != null && (origins.size() != 1 || !origin.equals(origins.getFirst()))
                || "cross-site".equals(fetchSite) || "same-site".equals(fetchSite)) {
                return rejections.reject(exchange, HttpStatus.FORBIDDEN, "ORIGIN_FORBIDDEN");
            }
            HttpMethod method = request.getMethod();
            if (!quotas.api() || (path.equals("/api/auth/login") || path.equals("/api/auth/register"))
                && !quotas.loginIngress()) {
                return rejections.reject(exchange, HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED");
            }
            boolean writes = method == HttpMethod.POST || method == HttpMethod.DELETE;
            if (writes && (ApiPaths.conversation(path) || path.startsWith("/api/auth/"))
                && !"1".equals(headers.getFirst(REQUEST_HEADER))) {
                return rejections.reject(exchange, HttpStatus.FORBIDDEN, "REQUEST_HEADER_REQUIRED");
            }
            return chain.filter(exchange);
        };
    }
}
