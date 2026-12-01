package com.example.mental;

import java.util.stream.Collectors;
import org.springframework.http.server.PathContainer;
import org.springframework.web.server.ServerWebExchange;

final class ApiPaths {
    private ApiPaths() {}

    static String decoded(ServerWebExchange exchange) {
        return exchange.getRequest().getPath().pathWithinApplication().elements().stream()
            .filter(PathContainer.PathSegment.class::isInstance)
            .map(PathContainer.PathSegment.class::cast)
            .map(PathContainer.PathSegment::valueToMatch)
            .collect(Collectors.joining("/", "/", ""));
    }

    static boolean conversation(String path) {
        return path.startsWith("/api/chat/") || path.startsWith("/api/sessions/");
    }
}
