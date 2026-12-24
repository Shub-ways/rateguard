# Changelog

## Unreleased (1.2.0-SNAPSHOT)

### Changes

- **Sample Redis tests: first connection** (PR #18): `OrdersRedisTest` in the sample application
  sometimes failed in `scripts/verify-starter.ps1` when RateGuard's first Redis connection took
  longer than 500 ms to set up in a cold JVM under parallel builds. The test now sets
  `rateguard.redis.command-timeout=5s` for its own instances only.
- **Failure details:** the sample's failed assertions list each request's path, status and time,
  and the start of the body for answers other than 2xx. A failed starter combination keeps its
  build log and Surefire reports in `target/verify-starter-failures/`.
- **CI:** when the starter job fails, those files are uploaded as the `verify-starter-failures`
  artifact.

Unchanged: RateGuard's Redis timeout defaults (500 ms) and its runtime behavior.

## v1.1.0 (2026-12-24)

> **Security:** 1.0.0 has three known issues that can let requests reach protected paths
> without RateGuard's API-key identification and quota enforcement. 1.1.0 fixes all three.
> Affected setups and workarounds: [SECURITY.md](SECURITY.md#known-issues-in-100).

### Upgrading from 1.0.0

Upgrade to get the security fixes. These changes can break a 1.0.0 setup:

- **`rateguard.protected-paths` is required.** It no longer defaults to `/api/**`; an empty
  list stops the startup. The bundled service sets it in `application.yml`.
- **Startup is stricter.** Unknown `rateguard.*` properties, an empty `rateguard.enabled`, and
  excluded paths that cover a whole protected pattern stop the startup instead of being ignored.
- **Requests are checked on every dispatch.** Includes, asynchronous dispatches and error-page or
  exception-handler forwards to protected paths now need a valid API key and count against the
  quota, once per request. Code that relied on reaching them unchecked will now see 401 or 429.
- **Error pages at protected paths are checked.** An error page of the application's own whose
  location is a protected path now needs a valid API key and counts against the quota, like the
  endpoint it is; without one the client gets 401 or 429 instead of the page. Spring Boot's error
  controller (`/error`, or `spring.web.error.path`) is still shown without a check. Move error
  pages that only render the error to an unprotected path, or implement them as an `ErrorController`.
- **Java packages moved** from `com.portfolio.ratelimiter.service.config`, `.identity` and
  `.web.RateLimitFilter` to `com.portfolio.ratelimiter.spring`.
- **`rateguard.enabled=false`** creates no RateGuard beans at all, instead of a disabled filter.
- **RateGuard uses its own Redis connection** and no longer changes the application's.
- **Rebuild with `clean`** once: an old `rateguard-service-1.0.0.jar` in `target/` makes
  `docker compose build` fail.

Unchanged: the Redis keys of the 1.0.0 algorithms, the status codes and `X-RateLimit-*` /
`Retry-After` headers, and the defaults `FAIL_CLOSED` and `API_KEY`.

### Changes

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
- **Security fix: protected paths reachable through non-canonical URL spellings** (`495629e`).
  Spellings that the servlet container normalises (repeated slashes, dot segments, path
  parameters) weren't recognised as protected. Such requests bypassed RateGuard's API-key
  identification and quota enforcement. The service's own demo
  endpoint answered them with 404, but servlets below a protected path, and Spring MVC with its
  older Ant path matcher, were reachable. v1.0.0 is affected. See [SECURITY.md](SECURITY.md).
- **Security fix: internal dispatches** (`495629e`). An unprotected endpoint that reached a
  protected path by an asynchronous dispatch, an include, a forward from an exception handler or a
  forward made by an error page bypassed RateGuard's API-key identification and quota
  enforcement. Plain forwards
  already were. Each request is still counted once. v1.0.0 is affected.
- **Security fix: error pages located at protected paths.** An error page that an application
  registered at a protected path, for example a business endpoint that is also an error page, was
  shown without RateGuard's API-key identification and quota enforcement to any request that
  ended in that error. It is now checked like a forward to the path, and charged at most once per
  request. Only an error dispatch that Spring MVC serves with an `ErrorController` is exempt,
  decided by the handler, not by the configured path. Fixed by `0a3f76f` (merged as `4d23277`,
  PR #14). v1.0.0 and `main` before `4d23277` are affected. See [SECURITY.md](SECURITY.md).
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
- **Tests:** the full suite grew from 128 tests in 1.0.0 to 436 (90 core, 33 redis,
  183 starter, 55 service, 75 playground), with 0 skipped; CI fails on any skip. New
  tests cover the starter, route policies and client groups, the three security fixes,
  Redis outages (46), the Redis sliding-window log (25) and the playground (75). One
  old case, which expected the Redis sliding-window log to be refused, was removed. CI
  also runs the libraries on Java 21 (306 tests) and the starter in an independent
  application with Spring Boot 4.0.11, 4.1.3, 4.1.4 and 4.2.1 on Java 21 and 25.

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
