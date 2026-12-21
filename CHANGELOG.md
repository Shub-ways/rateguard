# Changelog

## Unreleased (1.1.0-SNAPSHOT)

- **Route policies and client groups** (`rateguard.policies`, `rateguard.group-limits`,
  `rateguard.client-identification.groups`): different quotas per route and for groups such as
  `premium`, whose members are API keys or decided by an application's `ClientGroupResolver`.
  An application's resolver must run after Spring Security (`rateguard.filter-order`), unless
  `rateguard.client-identification.allow-group-resolver-before-security=true`.
  The first matching policy wins; each one is charged at most once per request, also across
  forwards, includes and differently spelled URLs. Without these settings nothing changes,
  including Redis keys and metrics. See [docs/STARTER.md](docs/STARTER.md#route-policies-and-client-groups).
- **`rateguard.redis.local-fallback.max-clients` now bounds all local buckets together**, those of
  every policy and group. Without policies or groups there is one, as before.
- **One circuit breaker for all of RateGuard's Redis limiters.** `CircuitBreakerRateLimiter.guard`
  and `ClientCapacity` are new in `rateguard-core`.
- **Security fix: protected paths could be reached without being counted.** URLs such as
  `//api/x`, `/a/../api/x` or `/;a/api/x` didn't match `/api/**`, although the servlet
  container resolves them to it. The service's own demo endpoint answered them with 404, but
  servlets below a protected path, and Spring MVC with its older Ant path matcher, were reachable
  without limit. v1.0.0 is affected.
- **Security fix: internal dispatches.** An unprotected endpoint that reached a protected path by an
  asynchronous dispatch, an include, a forward from an exception handler or a forward from an error
  page was not counted. Plain forwards already were. Each request is still counted once.
- **Stricter startup:** unknown `rateguard.*` names in configuration files, an empty
  `rateguard.enabled`, and exclusions that cover a whole protected pattern stop the startup.
- **Spring Boot starter** (`rateguard-spring-boot-starter`): the service's filter and
  configuration as a dependency for other applications. See [docs/STARTER.md](docs/STARTER.md).
- **`rateguard.protected-paths` is required** and no longer defaults to `/api/**`. The service
  sets it in its `application.yml`, so nothing changes there. Patterns must start with `/`.
- **RateGuard has its own Redis connection** and no longer changes the application's one. New:
  `rateguard.redis.command-timeout`, `rateguard.redis.connect-timeout` and `rateguard.filter-order`.
- **`rateguard.enabled=false`** now creates no RateGuard beans at all, instead of a disabled filter.
- **Java packages:** `com.portfolio.ratelimiter.service.config`, `.identity` and
  `.web.RateLimitFilter` moved to `com.portfolio.ratelimiter.spring`. The libraries need
  Java 21, the service still 25.
- **Build with `clean`** once after updating: an old `rateguard-service-1.0.0.jar` in `target/`
  would make `docker compose build` fail.
- **Circuit breaker for Redis,** on by default. After 5 consecutive failures
  Redis is left alone and the failure mode applies at once, instead of after a
  timeout per request. One request per second probes Redis. Recovery can
  therefore take up to about 1 s longer. Settings:
  `rateguard.redis.circuit-breaker.*`; `enabled=false` restores the old behaviour.
- **New failure mode `LOCAL_FALLBACK`** (opt-in; the default is still
  `FAIL_CLOSED`): while Redis is down, each instance limits clients with its own
  token bucket. Limits are approximate during that time, and responses carry
  `X-RateGuard-Enforcement: local`.
- **Faster recovery:** a lost Redis connection is retried at least once per
  second (before: up to 30 s apart), and the host name is looked up again each
  time. Before, instances kept using the old address if Redis came back under a
  new one.
- **Metrics:** `rateguard.circuit.state`, `.transitions`, `.skipped`,
  `rateguard.fallback.clients`, and the outcomes `local_allowed` and
  `local_rejected`.
- **Outage log lines** appear at most every 10 s if Redis fails and answers in
  turn. Before, they could repeat for every request.
- **Redis sliding-window log:** `rateguard.algorithm=SLIDING_WINDOW_LOG` now
  works with `rateguard.backend=REDIS`. It enforces an exact rolling window
  across instances with one atomic Lua script on a sorted set. Startup used to
  refuse this combination. `rateguard.limit` may be at most 10,000 here; other
  algorithms are not affected. The sliding-window counter is still in-memory only.
- **Optional API playground** (`rateguard-playground`, Compose profile
  `playground`): a localhost-only page that sends real request bursts through
  nginx and shows every response. Keys stay on the server. See
  [docs/PLAYGROUND.md](docs/PLAYGROUND.md).
- **Compose:** the host port can be changed with `RATEGUARD_PORT` (default
  still 8080).
- **Tests:** 75 new playground tests and 25 for the Redis sliding-window log.
  One old case, which expected that algorithm to be refused, was removed.
  46 more for outages.

## v1.0.0 (2026-11-27)

First release.

### Features

- **Four in-memory algorithms** behind one `RateLimiter` interface: fixed
  window, sliding-window log, sliding-window counter and token bucket.
  They use integer-only arithmetic, per-key atomic updates, eviction that
  never changes a decision, and an injectable `Clock`.
- **Redis backend** for fixed window and token bucket. Each request is one
  atomic Lua script, using Redis server time, namespaced keys with bounded
  TTLs, and hashed client ids.
- **Spring Boot 4.1 HTTP service:**
  - Responses: 200 with `X-RateLimit-Limit` / `X-RateLimit-Remaining`; 429
    with `Retry-After`; 401 for a missing or invalid API key, with no IP
    fallback.
  - Client identification: API-key mode or IP mode.
  - Configuration: backend and algorithm chosen in config, which is
    validated at startup.
  - Redis failures: `FAIL_OPEN` / `FAIL_CLOSED` (503, never a 429).
  - Metrics with low-cardinality tags only.
- **Docker Compose:** Redis + two instances + nginx (round robin, no retries,
  internal network).

### Verification

- **128 automated tests, 0 skipped,** including Testcontainers tests against
  real Redis. CI fails if any test is skipped.
- **Two instances:** 1,000 concurrent HTTP requests with quota 100 gave
  exactly 100 accepted and 900 rejected (JUnit, and 6 of 6 k6 trials).

### Performance

- **Removed per-call lock contention** on the Lua script SHA (`ca9bf13`).
  Measured +112.8% to +116.7% throughput and −27% p99 on the Redis path, in
  an interleaved same-session benchmark. See [docs/CASE-STUDY.md](docs/CASE-STUDY.md).
- **Full JMH, k6 and heap results** in [docs/BENCHMARKS.md](docs/BENCHMARKS.md).

### Known limitations

- **Untested setups:** single Redis node only (no Cluster or replica
  failover tested); no TLS to Redis.
- **Quota resets:** the Compose Redis has no persistence, so a Redis
  restart resets quotas.
- **Sliding windows** are in-memory only.
- **Laptop benchmarks:** absolute numbers are machine-specific.
