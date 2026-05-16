# Uber API Gateway

Production-ready Spring Cloud Gateway for the ride-sharing platform.

## Architecture

```
Client
  │
  ▼
API Gateway (:8080)
  ├── AuthenticationFilter     — JWT validation, role enforcement, header propagation
  ├── RequestLoggingFilter     — structured logging, correlation id, latency
  ├── RequestRateLimiter       — Redis sliding-window per IP / per user
  ├── CircuitBreaker           — Resilience4j per downstream service
  └── Retry                    — 2 retries on 502/503, GET only
        │
        ├── lb://ride-matching-service (:8081)
        │     POST  /ride/fare-estimate
        │     PATCH /ride/request
        │     PATCH /ride/driver/accept   [DRIVER role]
        │     PATCH /ride/driver/update   [DRIVER role]
        │
        └── lb://location-service (:8082)
              POST  /location/update      [DRIVER role, 500 req/s per driver]
```

## Key Design Decisions

| Concern | Choice | Reason |
|---|---|---|
| Runtime | Netty (reactive) | Non-blocking I/O; handles 100K+ concurrent connections with fixed thread pool |
| Service discovery | Eureka | Already used by downstream services; `lb://` URIs enable automatic load-balancing |
| Rate limiting | Redis token-bucket | Distributed; survives gateway restarts; separate limits per route |
| Auth propagation | `X-User-Id` / `X-User-Role` headers | Services never re-parse JWT; gateway is the single trust boundary |
| Circuit breaker | Resilience4j per service | Independent windows; location CB recovers faster than ride CB |
| Fallback | In-process controller | Returns a graceful 503 JSON response; client can retry or show a UI message |

## Running Locally

```bash
cp .env.example .env
docker-compose up -d redis eureka
./mvnw spring-boot:run -Dspring-boot.run.profiles=local
```

Or the full stack:

```bash
docker-compose up
```

## Running Tests

```bash
./mvnw test
```

## Scalability Notes

- **Horizontal scaling**: The gateway is stateless. Add instances behind an NLB; Eureka handles peer-awareness automatically.
- **Rate limiting state**: Stored in Redis. All gateway replicas share the same window — no per-instance quota drift.
- **Backpressure**: Netty's event loop + Project Reactor propagate backpressure end-to-end. No thread-pool exhaustion under spike load.
- **Location route quota**: Drivers emit GPS pings at ~1 Hz. The `/location/update` route uses `userKeyResolver` (per driver) at 500 req/s burst so active drivers don't pool quota with each other.
- **Circuit breaker tuning**: `rideService` CB has a longer open-state (30 s) because a mis-matched ride is worse than a delayed one. `locationService` CB recovers in 15 s since stale location is tolerable briefly.
- **JVM**: `MaxRAMPercentage=75` + G1GC in the Dockerfile prevents OOM on containerised deployments.

## Environment Variables

| Variable | Default | Description |
|---|---|---|
| `JWT_SECRET` | *(required in prod)* | HMAC-SHA256 signing key, min 32 chars |
| `REDIS_HOST` | `localhost` | Redis host for rate limiting |
| `EUREKA_URI` | `http://localhost:8761/eureka` | Eureka server URL |
| `TRACING_SAMPLE_RATE` | `0.1` | Zipkin sampling rate (0.0–1.0) |
| `SERVER_PORT` | `8080` | Gateway listen port |
