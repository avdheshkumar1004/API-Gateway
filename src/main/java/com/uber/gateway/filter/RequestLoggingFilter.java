package com.uber.gateway.filter;

import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Logs request arrival and response, attaches a correlation requestId to every log line
 * via MDC, and propagates it downstream as X-Request-Id so traces can be correlated
 * across services without requiring a full distributed-tracing sidecar in local/dev.
 */
@Slf4j
@Component
public class RequestLoggingFilter extends AbstractGatewayFilterFactory<Object> {

    private static final String REQUEST_ID_HEADER = "X-Request-Id";
    private static final String START_TIME_ATTR   = "requestStartTime";

    public RequestLoggingFilter() {
        super(Object.class);
    }

    @Override
    public GatewayFilter apply(Object config) {
        return (exchange, chain) -> {
            ServerHttpRequest request = exchange.getRequest();

            String requestId = resolveRequestId(request);
            long startTime = System.currentTimeMillis();

            // Build the mutated exchange once; use it for the rest of the filter chain
            org.springframework.web.server.ServerWebExchange mutatedExchange = exchange
                    .mutate()
                    .request(request.mutate().header(REQUEST_ID_HEADER, requestId).build())
                    .build();

            mutatedExchange.getAttributes().put(START_TIME_ATTR, startTime);

            String userId = request.getHeaders().getFirst("X-User-Id");
            MDC.put("requestId", requestId);
            MDC.put("userId", userId != null ? userId : "-");

            log.info("GATEWAY_IN  method={} path={} requestId={} userId={}",
                    request.getMethod(), request.getPath(), requestId, userId);

            return chain.filter(mutatedExchange)
                    .then(Mono.<Void>fromRunnable(() -> logResponse(mutatedExchange, requestId, startTime)))
                    .doFinally(signal -> MDC.clear());
        };
    }

    private String resolveRequestId(ServerHttpRequest request) {
        String existing = request.getHeaders().getFirst(REQUEST_ID_HEADER);
        return (existing != null && !existing.isBlank()) ? existing : UUID.randomUUID().toString();
    }

    private void logResponse(org.springframework.web.server.ServerWebExchange exchange,
                             String requestId, long startTime) {
        ServerHttpResponse response = exchange.getResponse();
        long duration = System.currentTimeMillis() - startTime;

        log.info("GATEWAY_OUT status={} path={} requestId={} duration={}ms",
                response.getStatusCode(),
                exchange.getRequest().getPath(),
                requestId,
                duration);
    }


}
