# Configuration, HTTP behaviour and operations

All settings are under `rateguard.*` in
[application.yml](../rateguard-service/src/main/resources/application.yml).
Invalid values and unknown names stop the application at startup instead of
failing at request time or being ignored. The same settings apply to your own application if it uses the
[starter](STARTER.md); the service is just its first user.

## Running

Requires JDK 25 and Maven 3.9+.

```powershell
mvn -DskipTests clean package

# Authenticated mode (default): keys come from the environment, never from committed files
$env:RATEGUARD_API_KEYS = "demo-key-123,demo-key-456"
java -jar rateguard-service/target/rateguard-service-1.1.0-SNAPSHOT.jar

# Local demo mode: one quota per client IP, no key needed
java -jar rateguard-service/target/rateguard-service-1.1.0-SNAPSHOT.jar --spring.profiles.active=demo
```

```console
$ curl -i -H "X-API-Key: demo-key-123" http://localhost:8080/api/v1/demo/resource
HTTP/1.1 200
X-RateLimit-Limit: 5
X-RateLimit-Remaining: 4
{"resource":"demo","status":"ok"}

# ...sixth request within the window:
HTTP/1.1 429
X-RateLimit-Limit: 5
X-RateLimit-Remaining: 0
Retry-After: 6
{"status":429,"error":"rate_limit_exceeded","message":"...","retryAfterSeconds":6}
```

For the two-instance setup, see [Distributed deployment](../README.md#quick-start-shared-quota-across-two-instances).

## HTTP behaviour

| Situation | Status | Headers |
| --- | --- | --- |
| Allowed | 200 (from the endpoint) | `X-RateLimit-Limit`, `X-RateLimit-Remaining` |
| Over the limit | 429 | the above, plus `Retry-After` (whole seconds, rounded up, never 0) |
| API-key mode, key missing or unknown | 401 | none; no quota is consumed and there is **no fallback to IP** |
| Redis unavailable, `FAIL_CLOSED` | 503 `rate_limiter_unavailable` | `Retry-After`; never reported as a 429 |
| Redis unavailable, `FAIL_OPEN` | request proceeds | no `X-RateLimit-*` headers, because no decision was made |
| Redis unavailable, `LOCAL_FALLBACK` | as for a normal decision: the endpoint's status, or 429 | the normal ones, but describing **this instance's** local quota, plus `X-RateGuard-Enforcement: local`. 503 as above if the instance tracks too many clients |
| Excluded path (`/actuator/**` by default) | unaffected | none |

`Retry-After` is the exact wait in milliseconds, rounded up to whole seconds
as RFC 9110 requires. Tests check that it is never early: 1 ms before
`Retry-After` the request is still rejected, and exactly at `Retry-After` it
succeeds.

## Properties

| Property | Default | Meaning |
| --- | --- | --- |
| `rateguard.enabled` | `true` | Master switch. If `false`, RateGuard adds nothing to the application and needs no other setting |
| `rateguard.backend` | `IN_MEMORY` | `IN_MEMORY` (per instance) or `REDIS` (shared by all instances) |
| `rateguard.algorithm` | `FIXED_WINDOW` | `FIXED_WINDOW`, `SLIDING_WINDOW_LOG`, `SLIDING_WINDOW_COUNTER`, `TOKEN_BUCKET` (Redis: all except `SLIDING_WINDOW_COUNTER`) |
| `rateguard.limit` | `5` | Requests per window. At most 10,000 for `SLIDING_WINDOW_LOG` on `REDIS` ([why](DISTRIBUTED.md#maximum-limit)) |
| `rateguard.window` | `60s` | Window length (`500ms`, `10s`, `1m`, ...) |
| `rateguard.token-bucket.capacity` | `limit` | Max burst (token bucket only) |
| `rateguard.token-bucket.refill-tokens` | `limit` | Tokens added per refill period, continuously |
| `rateguard.token-bucket.refill-period` | `window` | Refill period |
| `rateguard.protected-paths` | **required** (the service sets `/api/**`) | Spring path patterns to limit, starting with `/`. Startup fails without any ([how URLs are matched](STARTER.md#protected-paths)) |
| `rateguard.excluded-paths` | `/actuator/**` | Never limited; wins over `protected-paths` and every policy |
| `rateguard.policies[i].name` | none | Route policy name: 1–32 of `a-z`, `0-9`, `-`; `default` is reserved ([policies](STARTER.md#route-policies-and-client-groups)) |
| `rateguard.policies[i].paths` | none | Path patterns of the policy; the first policy with a match decides. They are protected even if `protected-paths` doesn't name them |
| `rateguard.policies[i].limit` | none, required | Requests per window on these paths, for the group `default` and groups without their own limit |
| `rateguard.policies[i].window` | `window` | Window of the policy |
| `rateguard.policies[i].algorithm` | `algorithm` | A token bucket here holds `limit` tokens and gains `limit` per window; `token-bucket.*` doesn't apply |
| `rateguard.policies[i].group-limits.<group>.limit` / `.window` | the policy's | Quota of a client group on the policy's paths |
| `rateguard.group-limits.<group>.limit` / `.window` | `limit` / `window` | Quota of a client group on the protected paths that no policy names. Can't be combined with `token-bucket.*` |
| `rateguard.filter-order` | `-2147483638` | Position of the filter. The default is before Spring Security ([details](STARTER.md#with-spring-security)) |
| `rateguard.eviction-interval` | `30s` | How often idle in-memory client records are removed |
| `rateguard.client-identification.mode` | `API_KEY` | `API_KEY` (authenticated) or `IP` (demos) |
| `rateguard.client-identification.api-key-header` | `X-API-Key` | Header carrying the key |
| `rateguard.client-identification.api-keys` | empty (the service uses `${RATEGUARD_API_KEYS:}`) | Comma-separated valid keys of the group `default`; `API_KEY` mode refuses to start without any key |
| `rateguard.client-identification.groups.<group>.api-keys` | none | Keys of a client group (e.g. `premium`). Also valid keys; each key in one group only. `API_KEY` mode only |
| `rateguard.client-identification.allow-group-resolver-before-security` | `false` | Lets an application's own `ClientGroupResolver` run before Spring Security, where nobody is authenticated yet. Without it, startup fails in that case. Only for resolvers that trust nothing a client can choose ([details](STARTER.md#route-policies-and-client-groups)) |
| `rateguard.redis.key-prefix` | `rateguard` | Namespace for all Redis keys |
| `rateguard.redis.failure-mode` | `FAIL_CLOSED` | `FAIL_CLOSED` (503 while Redis is down), `FAIL_OPEN` (requests pass, unlimited) or `LOCAL_FALLBACK` (each instance limits on its own, [approximate](DISTRIBUTED.md#local-fallback)) |
| `rateguard.redis.circuit-breaker.enabled` | `true` | `false`: every request tries Redis, even during an outage |
| `rateguard.redis.circuit-breaker.failure-threshold` | `5` | Consecutive failures after which Redis is left alone ([details](DISTRIBUTED.md#circuit-breaker)) |
| `rateguard.redis.circuit-breaker.recovery-interval` | `1s` | Time between probes while it is |
| `rateguard.redis.local-fallback.instances` | `1` | Number of app instances. Each enforces this fraction of the quota. **Left at 1, N instances allow up to N times the limit during an outage.** Compose sets 2 |
| `rateguard.redis.local-fallback.max-clients` | `10000` | Most local buckets one instance holds, for all policies and groups together; further clients get 503. Must be at least the number of API keys times the number of policies (named ones + 1) |
| `rateguard.redis.unavailable-retry-after` | `5s` | `Retry-After` sent with the 503 |
| `rateguard.redis.command-timeout` / `connect-timeout` | `500ms` / `500ms` | Upper bound on how long a request waits for Redis before the failure mode applies. The service takes them from `spring.data.redis.timeout` / `connect-timeout` |
| `rateguard.redis.time-source` | `REDIS_SERVER` | `REDIS_SERVER` (Redis `TIME`, the same clock for all instances) or `APPLICATION` (tests) |
| `rateguard.instance-id` | empty | If set, echoed as `X-RateGuard-Instance` (demo only) |
| `spring.data.redis.host` / `port` | `${REDIS_HOST:localhost}` / `${REDIS_PORT:6379}` | Redis location |
| `spring.data.redis.timeout` / `connect-timeout` | `500ms` / `500ms` | In the service: RateGuard's timeouts, see above. In your own application: only your connection's, not RateGuard's |

Behind a reverse proxy in `IP` mode, set
`server.forward-headers-strategy=native` so the container takes the client
IP from trusted proxies. The service never parses `X-Forwarded-For` itself,
because clients can forge it.

Settings of the optional web page: [PLAYGROUND.md](PLAYGROUND.md).

## Observability

| Endpoint / metric | Purpose |
| --- | --- |
| `/actuator/health`, `/health/liveness`, `/health/readiness` | Probes, never rate limited |
| `rateguard.requests{algorithm, outcome}` | Counter. With policies or groups configured, also tagged `policy` and `group` (names from the configuration; `none` for unidentified clients). `outcome` is `allowed`, `rejected` (decided by the configured backend), `local_allowed`, `local_rejected` (decided by the local fallback), `fail_open`, `fail_closed` or `unauthenticated` |
| `rateguard.circuit.state{state}` | 1 for the circuit breaker's current state (`closed`, `open`, `half_open`), 0 for the others |
| `rateguard.circuit.transitions{to}` | Counter of state changes |
| `rateguard.circuit.skipped` | Counter of decisions for which Redis was not called |
| `rateguard.fallback.clients` | Gauge of clients with a local bucket (`LOCAL_FALLBACK` only) |
| `rateguard.groups.unknown` | Counter of requests whose `ClientGroupResolver` named a group without a quota; they got the default quota |
| `rateguard.decision{algorithm}` | Timer (with policies or groups also tagged `policy`) around `RateLimiter.tryAcquire`. Includes calls skipped by the circuit breaker, so it gets very short during an outage |
| `rateguard.clients.tracked` | Gauge of in-memory client records |
| `rateguard.backend.available` | 1 if the last decision reached the backend, otherwise 0 |

Metric tags are deliberately low-cardinality: client identifiers and API keys
never appear in tags or logs. Only SHA-256 digests of keys are held in memory
and in Redis.

## Security considerations

RateGuard is a portfolio project, not a hardened product. Know these before
reusing it.

- **API keys are a static list from an environment variable.** There is no
  rotation, expiry or per-key quota. Anyone who can run `docker inspect` on
  the host can read them. For real use, load them from a secret store
  (Docker/Kubernetes secrets, Vault) and support rotation.
- **Plain SHA-256, not a password hash.** Keys are stored as unsalted
  SHA-256 digests. That's appropriate for long random API keys, not for
  human-chosen passwords.
- **No TLS anywhere.** Not between clients and nginx, between nginx and the
  apps, or between the apps and Redis. The Compose network is internal, but
  traffic inside it is plaintext. Redis over TLS works with Spring Boot's
  `spring.data.redis.ssl.*` settings, but Compose doesn't use it.
- **Redis has no authentication** in the Compose file. It's reachable only on
  the internal Docker network, which is fine for a demo but not for shared
  infrastructure. Set `requirepass` or ACLs, plus
  `spring.data.redis.password`.
- **`FAIL_OPEN` disables protection while Redis is down.** Clients are
  unlimited during the outage, and a slow Redis can let slightly more than
  the limit through (see [DISTRIBUTED.md](DISTRIBUTED.md)). The default is
  `FAIL_CLOSED`.
- **`LOCAL_FALLBACK` limits are approximate.** An outage gives every client up to
  one extra local quota per instance, on top of what it used in Redis. Whoever
  can take Redis down therefore gains that much, but not unlimited access.
  In `IP` mode, someone using more than `max-clients` addresses can make other
  new clients get 503 during an outage.
- **`IP` mode can be spoofed** if `server.forward-headers-strategy=native` is
  used without a trusted proxy in front. It's meant for local demos.
- **`X-RateGuard-Instance` reveals internal instance names.** Leave
  `rateguard.instance-id` empty outside demos.
- **Actuator:** `health`, `info` and `metrics` are exposed on the app. The
  nginx config only forwards `/actuator/health*`. Don't expose the app port
  directly.
- **Quota resets:** the Compose Redis has no persistence, so restarting
  Redis resets every quota.

To report a vulnerability, follow [SECURITY.md](../SECURITY.md). Known issues
in 1.0.0 are listed there too.
