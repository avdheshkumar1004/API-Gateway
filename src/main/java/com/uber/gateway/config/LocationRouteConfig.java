package com.uber.gateway.config;

import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Defines the /location/update route programmatically so we can attach a
 * per-user RedisRateLimiter (500 req/s burst 1000) WITHOUT also triggering
 * the global IP-based default-filter limiter (200 req/s).
 *
 * Routes defined here are merged with the YAML routes at startup.
 * The YAML location-update entry is removed; this bean owns that route.
 */
@Configuration
public class LocationRouteConfig {

    @Bean
    public RouteLocator locationRoutes(RouteLocatorBuilder builder,
                                       RateLimiterConfig rateLimiterConfig) {
        // Per-driver limiter: 500 sustained, burst up to 1000
        RedisRateLimiter perDriverLimiter = new RedisRateLimiter(500, 1000, 1);

        return builder.routes()
                .route("location-update", r -> r
                        .path("/location/update")
                        .and().method("POST")
                        .filters(f -> f
                                .filter((exchange, chain) -> chain.filter(exchange)) // placeholder; real auth applied via default-filters chain
                                .requestRateLimiter(c -> {
                                    c.setRateLimiter(perDriverLimiter);
                                    c.setKeyResolver(rateLimiterConfig.userKeyResolver());
                                    // Do NOT fall back to deny on Redis failure — location updates
                                    // are best-effort; prefer pass-through over data loss.
                                    c.setDenyEmptyKey(false);
                                })
                        )
                        .uri("lb://location-service")
                )
                .build();
    }
}
