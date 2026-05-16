# Local Testing Guide — Uber API Gateway

Step-by-step manual test of the complete ride lifecycle through the gateway.

---

## Architecture at a Glance

```
curl / Postman
     │
     ▼  :8080
API Gateway           ← JWT auth, rate limiting, logging, circuit breaker
     │
     │  RewritePath
     ▼  :8081
Ride Matching Service ← auth, fare, matching, driver accept, location update
```

---

## Prerequisites

### 1. Docker Desktop

Must be running. Verify:

```bash
docker info | head -3
```

### 2. Redis (rate limiter)

```bash
docker run -d --name uber-redis -p 6379:6379 \
  redis:7-alpine redis-server --maxmemory 256mb --maxmemory-policy allkeys-lru
```

Verify:

```bash
docker exec uber-redis redis-cli ping   # → PONG
```

### 3. Ride Matching Service dependencies (LocalStack + Redis)

The ride-matching service needs DynamoDB and SQS via LocalStack:

```bash
cd "/Users/avdheshkumar/Desktop/Ride Matching Service"
docker-compose up -d
```

Wait ~20 s for LocalStack to finish seeding tables.

### 4. Start the Ride Matching Service

```bash
cd "/Users/avdheshkumar/Desktop/Ride Matching Service"
SPRING_PROFILES_ACTIVE=local mvn spring-boot:run
```

Wait until you see `Started RideMatchingApplication` in the console, then **leave it running** and open a new terminal tab.

Verify it's healthy:

```bash
curl -s http://localhost:8081/actuator/health | python3 -m json.tool
```

Expected: `"status": "UP"`

### 5. Start the API Gateway

**The JWT secret must match the ride-matching service exactly.**

```bash
cd "/Users/avdheshkumar/Desktop/API Gateway"
SPRING_PROFILES_ACTIVE=local \
  mvn spring-boot:run \
  -Dspring-boot.run.jvmArguments="-Dapp.jwt.secret=local-dev-secret-must-be-32-chars-min!!"
```

Verify:

```bash
curl -s http://localhost:8080/actuator/health
```

Expected: `{"status":"UP"}`

---

## Phase 1 — Gateway Security (No Downstream Needed)

These tests pass even without the ride-matching service running.

### 1.1 — Health endpoint is public (no token required)

```bash
curl -s http://localhost:8080/actuator/health
```

**Expected:** `200 {"status":"UP"}`

---

### 1.2 — Protected route without a token → 401

```bash
curl -s -w "\nHTTP %{http_code}" \
  -X POST http://localhost:8080/ride/fare-estimate \
  -H "Content-Type: application/json" \
  -d '{"source":{"latitude":12.9716,"longitude":77.5946},"destination":{"latitude":12.9352,"longitude":77.6245}}'
```

**Expected:** `HTTP 401`
```json
{"status":401,"error":"Unauthorized","message":"Missing or malformed Authorization header"}
```

---

### 1.3 — Tampered / invalid token → 401

```bash
curl -s -w "\nHTTP %{http_code}" \
  -X POST http://localhost:8080/ride/fare-estimate \
  -H "Authorization: Bearer this.is.garbage"
```

**Expected:** `HTTP 401`

---

### 1.4 — RIDER token on a DRIVER-only route → 403

You need a real JWT. Get one in Phase 2 first, then come back here with the RIDER token.

```bash
RIDER_TOKEN="<paste rider token from step 2.1>"

curl -s -w "\nHTTP %{http_code}" \
  -X PATCH http://localhost:8080/ride/driver/accept \
  -H "Authorization: Bearer $RIDER_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"rideId":"any","accepted":true}'
```

**Expected:** `HTTP 403`
```json
{"status":403,"error":"Forbidden","message":"Insufficient role: required=DRIVER"}
```

---

### 1.5 — Unknown path → 404

```bash
curl -s -w "\nHTTP %{http_code}" http://localhost:8080/does-not-exist
```

**Expected:** `HTTP 404`

---

## Phase 2 — Authentication (Direct to Service, Port 8081)

Auth calls hit the ride-matching service directly — the gateway does not route `/api/v1/auth/*`. These give you the JWTs that all gateway calls use.

### 2.1 — Register a Rider

```bash
curl -s -X POST http://localhost:8081/api/v1/auth/register \
  -H "Content-Type: application/json" \
  -d '{
    "name": "Alice Rider",
    "email": "alice@test.com",
    "phone": "9000000001",
    "password": "password123",
    "role": "RIDER"
  }' | python3 -m json.tool
```

**Expected:** `201` with a `token` field.

```bash
# Save the token for the rest of the session
RIDER_TOKEN="<paste token here>"
```

---

### 2.2 — Register a Driver

```bash
curl -s -X POST http://localhost:8081/api/v1/auth/register \
  -H "Content-Type: application/json" \
  -d '{
    "name": "Bob Driver",
    "email": "bob@test.com",
    "phone": "9000000002",
    "password": "password123",
    "role": "DRIVER",
    "vehicleModel": "Toyota Innova",
    "licensePlate": "KA01AB1234"
  }' | python3 -m json.tool
```

**Expected:** `201` with a `token` field.

```bash
DRIVER_TOKEN="<paste token here>"
```

---

### 2.3 — Login (re-issue token)

```bash
curl -s -X POST http://localhost:8081/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"alice@test.com","password":"password123"}' | python3 -m json.tool
```

**Expected:** `200` with a fresh `token`.

---

## Phase 3 — Ride Lifecycle Through the Gateway

All calls below go to **port 8080** (the gateway). The gateway validates the JWT, rewrites the path, and forwards to port 8081.

### 3.1 — Fare Estimate (Rider)

```bash
curl -s -X POST http://localhost:8080/ride/fare-estimate \
  -H "Authorization: Bearer $RIDER_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "source": {
      "latitude": 12.9716,
      "longitude": 77.5946,
      "address": "Cubbon Park, Bengaluru"
    },
    "destination": {
      "latitude": 12.9352,
      "longitude": 77.6245,
      "address": "Koramangala, Bengaluru"
    }
  }' | python3 -m json.tool
```

**Expected:** `200` with `fare`, `etaMinutes`, and a `rideId`.

```bash
# Save the rideId — it flows through every subsequent step
RIDE_ID="<paste rideId here>"
```

**What the gateway did:**
- Validated the RIDER JWT
- Propagated `X-User-Id` and `X-User-Role` headers downstream
- Rewrote path `/ride/fare-estimate` → `/api/v1/rides/fare-estimate`
- Logged `GATEWAY_IN` + `GATEWAY_OUT` with latency

---

### 3.2 — Request the Ride (Rider confirms the estimate)

```bash
curl -s -X PATCH http://localhost:8080/ride/request \
  -H "Authorization: Bearer $RIDER_TOKEN" \
  -H "Content-Type: application/json" \
  -d "{\"rideId\": \"$RIDE_ID\"}" | python3 -m json.tool
```

**Expected:** `200` with `status: "MATCHING"` and message `"Matching in progress"`.

**What happens internally:** The service puts the ride on the SQS queue; the matching loop finds nearby drivers and contacts them. Because we are in local/dev, driver notification uses a polling mechanism — proceed to 3.3 immediately.

---

### 3.3 — Driver Accepts the Ride

```bash
curl -s -X PATCH http://localhost:8080/ride/driver/accept \
  -H "Authorization: Bearer $DRIVER_TOKEN" \
  -H "Content-Type: application/json" \
  -d "{
    \"rideId\": \"$RIDE_ID\",
    \"accepted\": true
  }" | python3 -m json.tool
```

**Expected:** `200` `"Ride accepted"` or `"Response recorded but matching window may have expired"` if the 10 s matching window elapsed.

> **Tip — if the window keeps expiring:** Increase `app.matching.driver-response-timeout-seconds` to `60` in the ride-matching service local config and restart it.

**Gateway enforcement:** This route requires `role = DRIVER`. Use `$RIDER_TOKEN` here and confirm you get `403`.

---

### 3.4 — Poll Ride Status (directly on service)

```bash
curl -s http://localhost:8081/api/v1/rides/$RIDE_ID \
  -H "Authorization: Bearer $RIDER_TOKEN" | python3 -m json.tool
```

**Expected status progression:** `MATCHING` → `MATCHED` → (after step 3.5) `PICKED_UP`

---

### 3.5 — Driver Updates Status to PICKED_UP

```bash
curl -s -X PATCH http://localhost:8080/ride/driver/update \
  -H "Authorization: Bearer $DRIVER_TOKEN" \
  -H "Content-Type: application/json" \
  -d "{
    \"rideId\": \"$RIDE_ID\",
    \"status\": \"PICKED_UP\"
  }" | python3 -m json.tool
```

**Expected:** `200` with `status: "PICKED_UP"`.

**Valid status transitions:**
```
MATCHED → PICKED_UP → DROPPED_OFF
```

---

### 3.6 — Driver Updates Status to DROPPED_OFF

```bash
curl -s -X PATCH http://localhost:8080/ride/driver/update \
  -H "Authorization: Bearer $DRIVER_TOKEN" \
  -H "Content-Type: application/json" \
  -d "{
    \"rideId\": \"$RIDE_ID\",
    \"status\": \"DROPPED_OFF\"
  }" | python3 -m json.tool
```

**Expected:** `200` with `status: "DROPPED_OFF"`. Ride is now in a terminal state.

---

## Phase 4 — Location Update Through the Gateway

The driver sends GPS pings through the gateway. This uses a per-driver rate limit (500 req/s) with the `X-User-Id` key resolver.

### 4.1 — Single Location Update

```bash
curl -s -X POST http://localhost:8080/location/update \
  -H "Authorization: Bearer $DRIVER_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "latitude": 12.9716,
    "longitude": 77.5946
  }' | python3 -m json.tool
```

**Expected:** `200` `"Location updated"`

**Gateway enforcement:** This route also requires `role = DRIVER`. Use `$RIDER_TOKEN` to confirm you get `403`.

---

### 4.2 — Rapid GPS Ping Burst (simulate driver app)

```bash
for i in $(seq 1 10); do
  curl -s -o /dev/null -w "ping $i: %{http_code}\n" \
    -X POST http://localhost:8080/location/update \
    -H "Authorization: Bearer $DRIVER_TOKEN" \
    -H "Content-Type: application/json" \
    -d "{\"latitude\": 12.97$(printf '%02d' $i), \"longitude\": 77.59$(printf '%02d' $i)}"
done
```

**Expected:** All 10 return `200`. The per-driver limit is 500/s so a burst of 10 should never throttle.

---

## Phase 5 — Rate Limiting

The global IP rate limit is 200 req/s (burst 400). You can observe the `X-RateLimit-*` headers or trigger a `429` by sending more than 400 requests in a very short burst.

### 5.1 — Check Rate Limit Headers

```bash
curl -sv http://localhost:8080/actuator/health 2>&1 | grep -i "ratelimit\|X-Rate"
```

**Expected headers:**
```
X-RateLimit-Remaining: 399
X-RateLimit-Requested-Tokens: 1
X-RateLimit-Burst-Capacity: 400
```

### 5.2 — Observe a 429 (optional, sends 450 quick requests)

```bash
for i in $(seq 1 450); do
  curl -s -o /dev/null -w "%{http_code}\n" \
    -X POST http://localhost:8080/ride/fare-estimate \
    -H "Authorization: Bearer $RIDER_TOKEN" \
    -H "Content-Type: application/json" \
    -d '{"source":{"latitude":12.97,"longitude":77.59},"destination":{"latitude":12.93,"longitude":77.62}}'
done | sort | uniq -c
```

**Expected output:** Mostly `200`, then some `429` once the token bucket empties.

---

## Phase 6 — Circuit Breaker

Stop the ride-matching service to observe the CB opening.

### 6.1 — Kill the Ride Matching Service

```bash
pkill -f "RideMatchingApplication" 2>/dev/null || pkill -f "ride-matching"
```

### 6.2 — Send Requests to Trigger CB Open

Send 6+ requests (minimum-number-of-calls = 5, failure-rate-threshold = 50%):

```bash
for i in $(seq 1 8); do
  echo -n "Request $i: "
  curl -s -w "%{http_code}" \
    -X POST http://localhost:8080/ride/fare-estimate \
    -H "Authorization: Bearer $RIDER_TOKEN" \
    -H "Content-Type: application/json" \
    -d '{"source":{"latitude":12.97,"longitude":77.59},"destination":{"latitude":12.93,"longitude":77.62}}'
  echo ""
  sleep 0.5
done
```

**Expected progression:**

| Request | Status | Reason |
|---------|--------|--------|
| 1–5 | `503` | Direct failures, CB still CLOSED (counting) |
| 6+ | `503` with `"degraded":true` | CB OPEN — fallback fires immediately, no downstream call |

### 6.3 — Observe the Fallback Response

```bash
curl -s -X POST http://localhost:8080/ride/fare-estimate \
  -H "Authorization: Bearer $RIDER_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"source":{"latitude":12.97,"longitude":77.59},"destination":{"latitude":12.93,"longitude":77.62}}' \
  | python3 -m json.tool
```

**Expected:**
```json
{
  "status": 503,
  "error": "Service Unavailable",
  "service": "ride-matching-service",
  "message": "Ride service is temporarily unavailable. Please retry in a moment.",
  "degraded": true
}
```

### 6.4 — Restart Service and Watch CB Half-Open → Closed

Restart the ride-matching service. After 30 seconds the CB enters HALF-OPEN and allows 3 probe requests through. If they succeed, the CB closes automatically.

```bash
# Restart service in background
cd "/Users/avdheshkumar/Desktop/Ride Matching Service"
SPRING_PROFILES_ACTIVE=local mvn spring-boot:run &

# Wait 35 s for CB half-open window
sleep 35

curl -s -w "\nHTTP %{http_code}" \
  -X POST http://localhost:8080/ride/fare-estimate \
  -H "Authorization: Bearer $RIDER_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"source":{"latitude":12.97,"longitude":77.59},"destination":{"latitude":12.93,"longitude":77.62}}'
```

**Expected:** `HTTP 200` — CB is CLOSED again.

---

## Phase 7 — Observability

### 7.1 — Structured Request Logs

Every request produces two log lines in the gateway console:

```
GATEWAY_IN  method=POST path=/ride/fare-estimate requestId=<uuid> userId=<id>
GATEWAY_OUT status=200 OK path=/ride/fare-estimate requestId=<uuid> duration=142ms
```

Verify `X-Request-Id` is forwarded to the downstream service by checking the ride-matching service log for the same `requestId`.

### 7.2 — Prometheus Metrics

```bash
curl -s http://localhost:8080/actuator/prometheus | grep -E "gateway_requests|resilience4j"
```

Key metrics to look for:

| Metric | What it Shows |
|--------|---------------|
| `spring_cloud_gateway_requests_seconds_count` | Request count per route |
| `spring_cloud_gateway_requests_seconds_sum` | Total latency per route |
| `resilience4j_circuitbreaker_state` | CB state (0=CLOSED, 1=OPEN, 2=HALF_OPEN) |
| `resilience4j_circuitbreaker_failure_rate` | Failure % for each CB |

### 7.3 — Gateway Route Summary

```bash
curl -s http://localhost:8080/actuator/gateway/routes | python3 -m json.tool
```

Lists all active routes with their predicates, filters, and target URIs.

---

## Summary Checklist

| # | Test | Expected |
|---|------|----------|
| 1.1 | Health (no token) | `200 UP` |
| 1.2 | Protected route, no token | `401` |
| 1.3 | Protected route, invalid token | `401` |
| 1.4 | RIDER token on DRIVER route | `403` |
| 1.5 | Unknown path | `404` |
| 2.1 | Register rider | `201 + token` |
| 2.2 | Register driver | `201 + token` |
| 2.3 | Login | `200 + token` |
| 3.1 | Fare estimate via gateway | `200 + rideId` |
| 3.2 | Request ride via gateway | `200 MATCHING` |
| 3.3 | Driver accept via gateway | `200 Ride accepted` |
| 3.4 | Poll ride status | `200 MATCHED` |
| 3.5 | Driver update PICKED_UP | `200 PICKED_UP` |
| 3.6 | Driver update DROPPED_OFF | `200 DROPPED_OFF` |
| 4.1 | Single location update | `200` |
| 4.2 | Burst of 10 GPS pings | All `200` |
| 5.1 | Rate limit headers | Headers present |
| 5.2 | 450 burst → throttle | Some `429` |
| 6.2 | Kill service → failures | `503` |
| 6.3 | CB open → fallback body | `503 degraded:true` |
| 6.4 | Restart service → CB closes | `200` |
| 7.1 | Structured logs | GATEWAY_IN/OUT lines |
| 7.2 | Prometheus metrics | Metrics present |
| 7.3 | Route summary | All 5 routes listed |

---

## Common Errors

| Error | Cause | Fix |
|-------|-------|-----|
| `401` on every request after login | JWT secret mismatch between gateway and ride-matching service | Start gateway with `-Dapp.jwt.secret=local-dev-secret-must-be-32-chars-min!!` |
| Gateway starts but Redis connection refused | Redis not running | `docker start uber-redis` |
| `Connection refused` on `/ride/*` | Ride matching service not running | Start service on port 8081 |
| CB never opens | Min-calls threshold not reached | Send at least 6 consecutive failing requests |
| `"matching window may have expired"` | 10 s driver response timeout elapsed | Increase `driver-response-timeout-seconds` to `60` in ride-matching service local config |
