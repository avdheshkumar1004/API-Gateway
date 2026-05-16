package com.uber.gateway.filter;

import com.uber.gateway.config.AppProperties;
import com.uber.gateway.exception.JwtAuthException;
import com.uber.gateway.model.TokenClaims;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.factory.AbstractGatewayFilterFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

/**
 * Validates the Bearer JWT on every request unless the path is in the public-paths list.
 * Propagates X-User-Id and X-User-Role downstream so services never have to re-parse JWT.
 *
 * Config example in application.yml:
 *   filters:
 *     - name: AuthenticationFilter
 *       args:
 *         requiredRole: DRIVER   # optional; omit to allow any authenticated user
 */
@Slf4j
@Component
public class AuthenticationFilter extends AbstractGatewayFilterFactory<AuthenticationFilter.Config> {

    private static final String BEARER_PREFIX = "Bearer ";
    private final JwtService jwtService;
    private final AppProperties properties;
    private final AntPathMatcher pathMatcher = new AntPathMatcher();

    public AuthenticationFilter(JwtService jwtService, AppProperties properties) {
        super(Config.class);
        this.jwtService = jwtService;
        this.properties = properties;
    }

    @Override
    public GatewayFilter apply(Config config) {
        return (exchange, chain) -> {
            String path = exchange.getRequest().getPath().value();

            if (isPublicPath(path)) {
                return chain.filter(exchange);
            }

            String authHeader = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);

            if (authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) {
                return unauthorized(exchange, "Missing or malformed Authorization header");
            }

            String token = authHeader.substring(BEARER_PREFIX.length());

            TokenClaims claims;
            try {
                claims = jwtService.validate(token);
            } catch (JwtAuthException ex) {
                log.warn("JWT validation failed for path={} reason={}", path, ex.getMessage());
                return unauthorized(exchange, ex.getMessage());
            }

            if (config.getRequiredRole() != null
                    && !config.getRequiredRole().equalsIgnoreCase(claims.getRole())) {
                return forbidden(exchange, "Insufficient role: required=" + config.getRequiredRole());
            }

            // Propagate verified identity downstream; never trust client-supplied X-User-Id
            ServerHttpRequest mutatedRequest = exchange.getRequest().mutate()
                    .header("X-User-Id", claims.getUserId())
                    .header("X-User-Role", claims.getRole())
                    .header("X-User-Email", claims.getEmail())
                    // Strip the raw token from downstream to reduce blast radius on log leakage
                    .headers(h -> h.remove(HttpHeaders.AUTHORIZATION))
                    .build();

            return chain.filter(exchange.mutate().request(mutatedRequest).build());
        };
    }

    private boolean isPublicPath(String path) {
        return properties.getAuth().getPublicPaths().stream()
                .anyMatch(pattern -> pathMatcher.match(pattern, path));
    }

    private Mono<Void> unauthorized(ServerWebExchange exchange, String reason) {
        return writeError(exchange, HttpStatus.UNAUTHORIZED, reason);
    }

    private Mono<Void> forbidden(ServerWebExchange exchange, String reason) {
        return writeError(exchange, HttpStatus.FORBIDDEN, reason);
    }

    private Mono<Void> writeError(ServerWebExchange exchange, HttpStatus status, String message) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);

        String body = String.format("{\"status\":%d,\"error\":\"%s\",\"message\":\"%s\"}",
                status.value(), status.getReasonPhrase(), message);

        var buffer = response.bufferFactory()
                .wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    @Data
    public static class Config {
        private String requiredRole; // optional role constraint
    }
}
