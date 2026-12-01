package com.example.mental;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component
final class ApiRejections {
    private final ObjectMapper json;
    private final RuntimeMetrics metrics;

    ApiRejections(ObjectMapper json, RuntimeMetrics metrics) {
        this.json = json;
        this.metrics = metrics;
    }

    Mono<Void> reject(ServerWebExchange exchange, HttpStatus status, String code) {
        var response = exchange.getResponse();
        String id = exchange.getAttribute(RequestIdFilter.KEY);
        metrics.failure(code);
        ApiErrors.log(id, code, null);
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        if (status == HttpStatus.TOO_MANY_REQUESTS) response.getHeaders().set("Retry-After", "60");
        return Mono.fromCallable(() -> json.writeValueAsBytes(new ApiProtocol.Envelope(id, "error", code,
                new ApiProtocol.Failure("请求未完成，请检查状态或稍后重试"))))
            .flatMap(bytes -> response.writeWith(Mono.just(response.bufferFactory().wrap(bytes))));
    }
}
