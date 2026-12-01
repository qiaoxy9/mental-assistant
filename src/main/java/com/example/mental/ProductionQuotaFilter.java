package com.example.mental;

import java.time.Duration;
import java.util.concurrent.TimeoutException;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Component
@Profile("production")
@Order(-700)
final class ProductionQuotaFilter implements WebFilter {
    private static final int BODY_LIMIT = 32 * 1024;
    private final RequestQuotas quotas;
    private final ApiRejections rejections;

    ProductionQuotaFilter(RequestQuotas quotas, ApiRejections rejections) {
        this.quotas = quotas;
        this.rejections = rejections;
    }

    @Override public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = ApiPaths.decoded(exchange);
        if (!path.startsWith("/api/")) return chain.filter(exchange);
        String account = exchange.getAttribute(ChatLoginFilter.ACCOUNT);
        if (account != null && ApiPaths.conversation(path) && !quotas.conversation(account)) {
            return rejections.reject(exchange, HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED");
        }

        if (exchange.getRequest().getMethod() != HttpMethod.POST) return chain.filter(exchange);
        boolean stream = "/api/chat/stream".equals(path);
        if (stream && (account == null || !quotas.acquireStream(account))) {
            return rejections.reject(exchange, HttpStatus.TOO_MANY_REQUESTS, "STREAM_LIMITED");
        }
        Mono<Void> request = Mono.defer(() -> withLimitedBody(exchange, chain));
        return stream ? request.doFinally(signal -> quotas.releaseStream(account)) : request;
    }

    private Mono<Void> withLimitedBody(ServerWebExchange exchange, WebFilterChain chain) {
        if (exchange.getRequest().getHeaders().getContentLength() > BODY_LIMIT) {
            return rejections.reject(exchange, HttpStatus.PAYLOAD_TOO_LARGE, "BODY_TOO_LARGE");
        }
        return DataBufferUtils.join(exchange.getRequest().getBody(), BODY_LIMIT)
            .timeout(Duration.ofSeconds(10))
            .map(buffer -> {
                try {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    return new Body(bytes, null);
                } finally {
                    DataBufferUtils.release(buffer);
                }
            })
            .defaultIfEmpty(new Body(new byte[0], null))
            .onErrorReturn(DataBufferLimitException.class, new Body(null, HttpStatus.PAYLOAD_TOO_LARGE))
            .onErrorReturn(TimeoutException.class, new Body(null, HttpStatus.REQUEST_TIMEOUT))
            .flatMap(body -> {
                if (body.error() != null) {
                    return rejections.reject(exchange, body.error(),
                        body.error() == HttpStatus.PAYLOAD_TOO_LARGE ? "BODY_TOO_LARGE" : "BODY_TIMEOUT");
                }
                var request = new ServerHttpRequestDecorator(exchange.getRequest()) {
                    @Override public Flux<DataBuffer> getBody() {
                        return body.bytes().length == 0 ? Flux.empty() : Flux.defer(() ->
                            Flux.just(exchange.getResponse().bufferFactory().wrap(body.bytes())));
                    }
                };
                return chain.filter(exchange.mutate().request(request).build());
            });
    }

    private record Body(byte[] bytes, HttpStatus error) {}
}
