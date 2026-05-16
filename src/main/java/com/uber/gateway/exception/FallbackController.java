package com.uber.gateway.exception;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * Circuit-breaker fallback endpoints.
 * When a downstream service's circuit opens, the gateway forwards the request here
 * and the client receives a graceful degraded response instead of a raw 503.
 */
@RestController
@RequestMapping("/fallback")
public class FallbackController {

    @RequestMapping(value = "/ride", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PATCH, RequestMethod.PUT})
    public Mono<ResponseEntity<Map<String, Object>>> rideFallback(ServerWebExchange exchange) {
        return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(degraded("ride-matching-service",
                        "Ride service is temporarily unavailable. Please retry in a moment.")));
    }

    @RequestMapping(value = "/location", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PATCH, RequestMethod.PUT})
    public Mono<ResponseEntity<Map<String, Object>>> locationFallback(ServerWebExchange exchange) {
        return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(degraded("location-service",
                        "Location service is temporarily unavailable. Location updates may be delayed.")));
    }

    private Map<String, Object> degraded(String service, String message) {
        return Map.of(
                "status", 503,
                "error", "Service Unavailable",
                "service", service,
                "message", message,
                "degraded", true
        );
    }
}
