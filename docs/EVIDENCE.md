# Evidence log

Verifiable facts for the project write-up. Each entry says how it was
obtained. **Measured** means observed in a run, **Verified** means checked by
an automated test, and **Design** means a property of the code. No performance
claim appears here until it has been benchmarked under stated conditions.

Environment for all runs so far: Windows 11 laptop, Temurin JDK 25.0.5,
Maven 3.10.2, Spring Boot 4.1.3.

## Milestone 2: core algorithms (2026-11-23)

| Fact | Type | Source |
| --- | --- | --- |
| 4 algorithms behind one `RateLimiter` interface | Design | `rateguard-core` |
| 68 automated tests, 0 failures | Verified | `mvn clean test`, core module |
| `retryAfter` exact to the millisecond for all 4 algorithms under 2,000 random requests each | Verified | `RateLimiterContractTest.retryAfterIsExactlyTheWaitNeeded` |
| Exactly `limit` (100) accepted out of 16,000 requests from 16 threads, all 4 algorithms | Verified | `RateLimiterContractTest.concurrentRequestsWithFrozenClockAcceptExactlyLimit` |
| Concurrent decisions identical to a single-threaded replay (8 threads × 2,000 requests on one key), all 4 algorithms | Verified | `RateLimiterContractTest.concurrentDecisionsMatchSequentialReplay` |
| The tests catch the bugs they target: clock read outside the lock fails the replay test for all 4 algorithms; a 1 ms retry error fails 2 tests | Verified (mutation check) | manual mutation run, 2026-11-23 |
| Found and fixed a stale-timestamp bug in the original fixed-window limiter | Design + regression test | `FixedWindowBehaviorTest.clockMovingBackwardsDoesNotResetTheWindow` |

## Milestone 3: HTTP service (2026-11-23)

| Fact | Type | Source |
| --- | --- | --- |
| 94 automated tests in total (68 core + 26 service), 0 failures | Verified | `mvn clean test` |
| HTTP 200 ×5 then 429, with correct `X-RateLimit-Limit` / `-Remaining` / `Retry-After` | Verified + Measured | `HttpRateLimitingTest`; live run with `curl` against the packaged jar |
| `Retry-After` rounds up (39.5 s → 40, 0.5 s → 1, 1 ms → 1) and is never early | Verified | `HttpRateLimitingTest.retryAfterRoundsUpAndIsAccurate` |
| Missing or unknown API key → 401, no quota consumed, no IP fallback | Verified + Measured | `HttpRateLimitingTest`; live `curl` |
| Health / liveness / readiness never limited, even when `/**` is protected | Verified (mutation-checked) | `PathRulesHttpTest` |
| Real Tomcat, 400 concurrent HTTP requests (2 keys × 200) from 32 client threads, limit 50/key: exactly 50 × 200 and 150 × 429 per key, with every `Remaining` value 49..0 seen exactly once | Verified | `ConcurrentHttpTest` |
| Algorithm chosen purely by configuration (all 4 selectable; token-bucket overrides applied) | Verified | `RateGuardConfigurationTest`, `TokenBucketHttpTest` |
| API keys never appear in logs, startup errors or metric tags | Verified | `HttpRateLimitingTest.logsNeverContainCredentials`, `.metricsUseOnlyLowCardinalityTags`, `RateGuardConfigurationTest.startupFailureNeverPrintsApiKeys` |
| Packaged service starts in about 3.4 s on the laptop above | Measured (single run, informational only) | Spring Boot startup log |
| `rateguard.decision` timer after 7 live requests: total 1.15 ms, max 0.94 ms (first, cold call) | Measured (7 samples, **not a benchmark**) | `/actuator/metrics/rateguard.decision` |

## Milestone 4: distributed Redis backend (2026-11-24)

### Verified without Docker

| Fact | Type | Source |
| --- | --- | --- |
| 2 Redis-backed algorithms (fixed window, token bucket); sliding windows are explicitly refused with `backend=REDIS` | Design + Verified | `RateGuardConfigurationTest.redisBackend*` |
| Backend chosen by configuration (`rateguard.backend`) through dependency injection; the `RateLimiter` interface is unchanged | Verified | `RateGuardConfigurationTest.redisBackendSelectsDistributedFixedWindowAndTokenBucket` |
| `FAIL_CLOSED`: backend failure → 503 `rate_limiter_unavailable` + `Retry-After`, no quota headers, never a 429; health probes stay UP; invalid keys still get 401 | Verified | `FailurePolicyHttpTest$FailClosed` |
| `FAIL_OPEN`: backend failure → request passes without quota headers; enforcement resumes from stored state on recovery | Verified | `FailurePolicyHttpTest$FailOpen` |
| One WARN per outage and one INFO on recovery, no per-request log spam; API keys never logged; `fail_open`/`fail_closed` counters and `rateguard.backend.available` gauge | Verified | `FailurePolicyHttpTest` |
| The original 94 tests still pass unchanged | Verified | `mvn clean test` |

### Verified with Docker (2026-11-26)

Environment: Docker Desktop 29.9.3 (WSL 2, 12 CPUs, 7.6 GiB for the VM),
Testcontainers 2.0.5, `redis:7.4.2-alpine`.

**Full suite.** Command: `mvn clean test`, at commit `75e0865`. Result:
**128 run, 0 failures, 0 errors, 0 skipped** (68 core + 13 redis + 47
service), in 144 s. All 26 tests that had been skipped without Docker now
execute.

| Fact | Type | Source |
| --- | --- | --- |
| Redis limiters make **exactly the same decisions** (allowed, limit, remaining, retryAfter) as the in-memory algorithms on 3,000 random requests, for fixed window and token bucket | Verified | `RedisRateLimiterTest.*MakesExactlyTheSameDecisionsAsInMemory` |
| Limiter level, 1,000 concurrent calls from 64 threads with limit 100: exactly 100 accepted, 900 rejected, remaining values 99..0 each seen once, 0 failures. Holds for fixed window (app clock and Redis clock) and token bucket | Verified | `RedisRateLimiterTest.*1000Concurrent*` |
| **2 application instances, 1 Redis:** 1,000 concurrent HTTP requests from one client from 50 client threads, alternating A and B, quota 100. **completed 1,000 · accepted 100 · rejected 900 · other statuses 0 · transport failures 0 · duplicate slots 0.** Both instances accepted requests (A=53/B=47 and A=52/B=48 in this run). Quota violations: **none** | Verified | `RedisMultiInstanceTest.*1000ConcurrentRequestsAcrossTwoInstancesAcceptExactly100` (fixed window and token bucket), `EVIDENCE` lines in test output |
| The fixed-window 1,000-request test was checked to stay inside one window by the Redis clock | Verified | same test |
| Shared quota alternating A/B (`Remaining` 9..0 across instances, then 429 on both); independent clients; window expiry; token refill; invalid keys create **no** Redis keys; keys look like `prefix:fw:5:60000:{key:<sha256>}` with no raw key and a bounded TTL | Verified | `RedisMultiInstanceTest` (9 tests) |
| Redis unreachable at startup: the app starts; `FAIL_CLOSED` → 503 + `Retry-After: 5` (not 429); `FAIL_OPEN` → 200 without quota headers; probes stay 200 | Verified | `RedisFailureModeTest` |
| Redis paused mid-traffic: commands time out (bounded by the 500 ms timeout), the policy applies, enforcement resumes after unpause; dropped connections (`CLIENT KILL`) reconnect automatically | Verified | `RedisFailureModeTest` |
| Timed-out commands **may still execute**: with Redis paused, both timed-out requests were applied after unpause (remaining 0 instead of 2, 3/3 runs) | Verified (behaviour documented) | `RedisFailureModeTest`, `EVIDENCE timeout-recovery` line |

### Docker Compose stack (2026-11-26)

Commands: `mvn -DskipTests package`, `docker compose up --build -d`, then
`./scripts/verify-shared-quota.ps1 -Requests 12`. Configuration: fixed window,
limit 5 per 60 s, `FAIL_CLOSED`, Redis server clock.

| Check | Result |
| --- | --- |
| Startup and readiness | redis → app-a / app-b → proxy came up in dependency order, all `healthy`. The apps started in 5.7 s each |
| Shared quota, 12 requests, 1 client | **5 × 200, 7 × 429, 0 other.** Requests alternated app-a/app-b (6/6). `Remaining` went 4→3→2→1→0 *across* the two instances. All 12 requests fell inside one fixed window by the Redis clock; the script waited for a new window when only 6 s were left |
| Earlier run, before the nginx fix (`00f90cf`) | Also 5 × 200 / 7 × 429, but split 10/2. app-b's **first ever** request for that client got 429 with `Remaining: 0`, which it could only know from the shared Redis state |
| Redis stopped, `FAIL_CLOSED` | 14 requests → all **503** `rate_limiter_unavailable`, `Retry-After: 5`, no quota headers; readiness through the proxy stayed 200 |
| Redis stopped, `FAIL_OPEN` (apps recreated with `RATEGUARD_REDIS_FAILUREMODE=FAIL_OPEN`) | 4 requests → all 200 **without** quota headers |
| Recovery after `docker compose start redis` | Enforcement resumed on both instances (200 with `Remaining` 4, 3, 2 alternating) |
| Logging during an outage | Exactly 1 WARN when it started and 1 INFO on recovery per instance, for 10 failed requests. Causes logged: `DnsErrorCauseException: Query failed with SERVFAIL` (app-a), `RedisException: Currently not connected. Commands are rejected.` (app-b) |
| Credentials | API keys found in container logs: 0; in git-tracked files: 0; `.env` not tracked. The startup log shows only `apiKeys=<2 configured>` |
| Networking | Only the proxy publishes a port (8080). Redis is not reachable from the host. The app containers have no outbound route (`Network is unreachable`). `redis` resolves through Compose service discovery |
| Proxy retries | `proxy_next_upstream off` is active. With app-a stopped, the affected request returned **504 to the client instead of being retried on app-b**, so no double counting |
| Metrics exposure | `/actuator/metrics` returns 404 through the proxy and is reachable only inside the network |

### Bugs and incorrect assumptions found by the Docker runs

| Found | Fix | Commit |
| --- | --- | --- |
| No `logback-test.xml` in the Redis module: DEBUG wire logs flooded output (including registry account metadata) and slowed the client, so 60 of 1,000 concurrent commands hit `RedisCommandTimeoutException` (reproduced on purpose with DEBUG forced on) | Quiet test logging; 5 s command timeout for the correctness tests; failure types reported by name | `75e0865` |
| The in-memory equivalence test's traffic produced too few rejections (all 3,000 decisions already matched) | Denser random traffic | `75e0865` |
| **Incorrect documentation:** "requests during an outage consume no quota". This is false for timeouts: commands already delivered to Redis run later | Test asserts the real guarantee; DISTRIBUTED.md documents refused vs. timed-out semantics | `75e0865` |
| Uneven nginx load balancing (10/2) across worker processes | Shared upstream `zone` | `00f90cf` |
| **Redis restart resets quotas:** the Compose Redis has persistence disabled, so a client that was over its quota before a restart got its full quota back afterwards | Documented as a trade-off in DISTRIBUTED.md (enable AOF or a replica if this matters) | docs |

### Still not verified

Redis Cluster or replica failover; TLS to Redis.

## Milestone 5: benchmarks (2026-11-26 / 27)

Full method, tables and limitations: [BENCHMARKS.md](BENCHMARKS.md).
Generated summary: [benchmarks/results/SUMMARY.md](../benchmarks/results/SUMMARY.md).

**Environment:**

- Machine: Intel i5-1335U (15 W, 2 performance + 8 efficiency cores, 12
  threads), 15.7 GiB RAM, Windows 11 build 26300, Balanced power plan,
  20–40% background desktop load.
- Software: JDK 25.0.5, Docker Desktop 29.9.3 (WSL 2, 12 CPUs, 7.6 GiB),
  k6 1.4.0, Redis 7.4.2, JMH 1.37.
- Container limits: app 2 CPU / 1 GiB, Redis 1 CPU, nginx 1 CPU, k6 4 CPU.

**Tests after the benchmark work:** `mvn clean test` at `ca9bf13`, run on
2026-11-27, gave **128 run, 0 failures, 0 skipped**.

### Measured (benchmarks; machine-specific)

| Fact | Workload | Trials | Evidence |
| --- | --- | --- | --- |
| **Lua-script SHA lock fix: +112.8% / +116.7% req/s, p99 −26.7% / −26.9%, p50 −74.7% / −74.3%** (2,488 req/s vs 1,169 and 1,148; p99 79.2 ms vs 108.0 and 108.2 ms) | k6, scenario C (1 instance + Redis), 50 VUs, interleaved images in one session, after-fix round compared with the before-fix rounds on either side | 3 × 30 s per round, 5 rounds | `results/k6/*-ab{3,4,5}-*` |
| Cause of the plateau: **47 of 81** sampled request threads parked in `DefaultRedisScript.getSha1()` before the fix, **0 of 81** after | k6 C, 25 VUs, 3 thread dumps each | 1 run each | BENCHMARKS.md "Finding" (counts observed live; raw dumps **not** committed) |
| In-memory limiter overhead vs no limiter at saturation (50 VUs): **−1.2% req/s, within noise** (ranges overlap); at 10 VUs −8.4% | k6 A vs B | 3 × 30 s | `results/k6/20261126-234916` |
| HTTP capacity with no limiter / in-memory limiter: **6,544 / 6,468 req/s** at 50 VUs, p99 60.3 / 62.3 ms, 0 errors | k6 A / B, 1 app container (2 CPUs), 50 keys | 3 × 30 s | same |
| Redis path after the fix: **2,488 req/s**, p99 79.2 ms at 50 VUs, 0 errors | k6 C | 3 × 30 s | `ab4-after-fix` |
| 2 instances + nginx (before the fix): 1,149–1,378 req/s, limited by **nginx at 91% of its 1-CPU cap**, not by app CPU | k6 D | 3 × 30 s | `20261126-234916` |
| In-memory decision cost: about 26M ops/s on 1 thread for every algorithm (HOT, reject path); 17–35M ops/s on 12 threads with independent keys; one contended key drops to 5–7M ops/s on 12 threads | JMH, 1 fork | 5 × 2 s | `results/jmh/20261126-231420` |
| Heap per client: fixed window 77 B, token bucket 85 B, sliding-window counter 101 B, sliding-window log 229 B → **1,125 B** at 100 stored requests | heap delta after GC, 100k clients | 3 (identical) | `memory-footprint.txt` |

### Verified (correctness under load, separate from capacity)

| Fact | Evidence |
| --- | --- |
| **6 of 6 k6 trials:** 1,000 requests from 1 client through nginx to 2 instances, quota 100 → **exactly 100 accepted, 900 rejected, 0 errors, 0 quota violations.** Each instance served 500, and both admitted requests (for example 45/55). Every trial was confirmed to stay inside one window by the Redis clock | `results/k6/20261126-234916/correctness`, `results/k6/20261127-002434/correctness` |
| JUnit/Testcontainers equivalents (fixed window and token bucket) pass in every full-suite run | `mvn clean test` |

### Failed or unusable runs, kept on purpose

| Run | Why | Treatment |
| --- | --- | --- |
| 3 × `*-smoke-FAILED-*` | Runner bugs (k6 env handling, comma splitting, PowerShell `.Keys` shadowing) | Fixed in `1955f73`; no measurements taken from them |
| JMH Redis set | Measured Docker Desktop port forwarding (p50 about 2 ms), not Redis | Kept; not used for claims |
| 2 JMH cells (fixed window SPREAD at 12 threads, token bucket SPREAD at 1 thread) | Error bars as large as the result | Kept; not used for claims |
| `20261127-002434` capacity (C/D after the fix) | System sleep during the stack warm-up, then upward drift; D also ran about 25% slower than in the previous session | Kept; superseded by the interleaved experiment for the fix comparison |
| A/B round 2 (after-fix, +39% vs round 1) | Measured while the session was still drifting | Reported; the claim uses rounds 3–5 |

### Not measured

Open-loop latency at a target arrival rate; unthrottled latency (no CPU
caps); D with a larger nginx CPU allowance; Redis Cluster; anything on
server hardware.

## API playground (2026-12-20)

Environment: the same laptop, Docker Desktop 29.9.3, JDK 25.0.5.1. These are
correctness checks, **not benchmarks**; no performance was measured.

| Fact | Type | Source |
| --- | --- | --- |
| The original suite is unchanged and passes: **128 run, 0 failures, 0 skipped** (68 + 13 + 47) | Verified | `mvn clean test`, the three RateGuard modules |
| New playground suite: **75 run, 0 failures, 0 skipped** | Verified | `mvn clean test`, `rateguard-playground` |
| JDK 25 `HttpClient` defaults: one `send()` of a GET reached a connection-dropping server **twice**; with `jdk.httpclient.redirects.retrylimit=1`, once | Measured (single experiment) | fixed setting covered by `BackendClientTest`, `StartedApplicationTest` |
| Playground → balancer → 2 RateGuard processes → Redis: 12 requests, limit 5: 5 × 200, 7 × 429, 6 per instance; a parallel burst of 20 also accepts exactly 5 | Verified | `RealBackendIntegrationTest` |
| A new identity gets a fresh quota; the other client's quota and all existing Redis keys stay | Verified | `RealBackendIntegrationTest` |
| The rest period of a replaced key follows `RATEGUARD_WINDOW` (window + 5 s) | Verified + Measured | `PlaygroundHttpTest.resetSwitchesToANewKeyAndThenWaitsForTheCooldown` (10 min window); live stack with a 20 s window: a used-up key came back with its full quota |
| Full Compose stack with the real nginx: 22 of 22 checks passed, including Redis, app and nginx outages | Measured | `scripts/verify-playground.ps1 -Faults` |
| The stack without the profile still works: 12 requests, 5 accepted, `app-a=6, app-b=6` | Measured | `scripts/verify-shared-quota.ps1` |
| Page states (loading, countdown, 503, manual retry, timeout, server gone) and no console or CSP errors | Measured (manual, headless Edge) | not automated in CI |

## Redis sliding-window log (2026-12-20)

Environment: the same laptop, Docker Desktop 29.9.3, `redis:7.4.2-alpine`.
Correctness, key size and worst-case trim time only; **request throughput and
latency were not measured**.

| Fact | Type | Source |
| --- | --- | --- |
| Full suite: **227 run, 0 failures, 0 skipped** (68 core + 33 redis + 51 service + 75 playground), 25 of them new | Verified | `mvn clean test`, RateGuard and playground modules run separately |
| Identical decisions to the in-memory log on 3,000 random requests; a separate check of the rolling-window definition on 2,000 | Verified | `RedisSlidingWindowLogRateLimiterTest` |
| 1,000 concurrent calls **in one millisecond**, limit 100: exactly 100 accepted, every slot distinct, 100 members stored | Verified | same class |
| 2 instances, 1 Redis: 1,000 concurrent HTTP requests, quota 100: exactly 100 accepted | Verified | `RedisMultiInstanceTest.slidingWindowLog1000ConcurrentRequestsAcrossTwoInstancesAcceptExactly100` |
| Entries stay unique while the clock jumps both ways (3,000 requests against a model) and with 8 limiter instances whose clocks are up to 7 s apart (1,000 concurrent: exactly 100 accepted, 100 stored) | Verified | `RedisSlidingWindowLogRateLimiterTest`, application clock; the Redis server clock itself was not moved |
| A limit above 10,000 stops startup for this algorithm on Redis only | Verified | `RateGuardConfigurationTest`, `RedisSlidingWindowLogRateLimiterTest.limitIsCappedForThisAlgorithmOnly` |
| The tests catch the bugs they target: colliding members, cutoff off by 1 ms, no clock-step guard, rejections extending the TTL. Each fails at least one test | Verified (mutation check) | manual mutation run, 2026-12-20 |
| Compose stack (nginx, 2 apps), limit 5 per 60 s: 5 accepted just before a fixed-window boundary, then **10 of 10 rejected** just after it | Measured | manual run, Redis clock |
| 22 of 22 playground checks pass with this algorithm, including outages | Measured | `scripts/verify-playground.ps1 -Faults` |

Key size with the limit used up (`MEMORY USAGE`, short test key):

| Limit | Members | Bytes | Encoding |
| ---: | ---: | ---: | --- |
| 5 | 5 | 208 | listpack |
| 100 | 100 | 3,120 | listpack |
| 128 | 128 | 3,632 | listpack |
| 129 | 129 | 14,896 | skiplist |
| 1,000 | 1,000 | 102,112 | skiplist |
| 10,000 | 10,000 | 1,133,600 | skiplist |

Above 128 members (Redis's default `zset-max-listpack-entries`) Redis changes
the encoding, and the key becomes about four times larger.

Why the limit is capped at 10,000: time for **one** script call that trims a
full log, read from Redis `SLOWLOG` in a separate container with no other load.
Redis serves no other client during that time. This is a single-laptop
measurement of the worst case, not a throughput benchmark.

| Limit | Bytes (full key) | Trim-everything call, each run (µs) |
| ---: | ---: | --- |
| 100 | 3,120 | 109, 115, 101, 135, 170 |
| 1,000 | 103,016 | 171, 166, 181, 221, 172 |
| 10,000 | 1,136,408 | 2,133, 2,236, 1,158, 1,111, 1,076 |
| 100,000 | 10,435,472 | 13,905, 15,402, 13,505, 13,209, 14,637 |
| 1,000,000 | 102,222,024 | 381,535, 308,195 |

Sizes differ slightly from the table above because the skiplist's layout is
partly random.

## Redis outage resilience (2026-12-20)

Environment: the same laptop, Docker Desktop 29.9.3, `redis:7.4.2-alpine`.
Timings are single observations from fault tests, **not benchmarks**.

| Fact | Type | Source |
| --- | --- | --- |
| Full suite: **273 run, 0 failures, 0 skipped** (88 core + 33 redis + 77 service + 75 playground), 46 of them new; no existing test case was changed | Verified | `mvn clean test`, RateGuard and playground modules run separately |
| 64 concurrent requests when a probe is due: exactly 1 reaches the backend, 63 are answered meanwhile | Verified | `CircuitBreakerRateLimiterTest` |
| Frozen Redis, open circuit, one client thread for 3 s: 526 to 1,130 requests answered in four runs, 2 of them waited for a timeout (the probes) | Verified | `RedisOutageTest.frozenRedisCostsAFewTimeoutsAndThenNothing` (asserts at most 3) |
| `LOCAL_FALLBACK`, 2 instances, Redis frozen, 400 concurrent requests from 2 clients, limit 20: each instance accepts exactly 10 per client | Verified | `RedisOutageTest` |
| A quota used up before an outage is still used up after it, and the stored state is byte-identical (window algorithms); all three Redis algorithms | Verified | `RedisOutageTest.anExhaustedQuotaIsStillExhaustedAfterRecovery` |
| `FAIL_CLOSED`, 2 instances, Redis cut off and then frozen under traffic, quota 300: never more than 300 accepted (278 to 284 in seven runs), only 200, 429 and 503 | Verified | `RedisOutageTest` |
| Redis restarted under another IP address, same host name: used again with its stored quota. **Without the fix the same test fails** ("not used again within 30 s") | Verified | `RedisAddressChangeTest`, RateGuard and Redis in containers on one Docker network |
| Local fallback capacity of 10,000: 40,000 new clients from 32 threads, exactly 10,000 accepted. With evictions running meanwhile, no slot is lost or used twice | Verified | `BoundedClientsTest` |
| Clients beyond the capacity get 503 and count as `fail_closed`, also under concurrency (64 threads, 1,280 clients, room for 10: 10 × 200, 1,270 × 503); the endpoint is never reached | Verified | `FailureOutcomeTest` |
| The tests catch the bugs they target: 15 planted bugs, e.g. several probes, late results changing the state, the old name lookup, capacity checked without reserving a slot. Each fails at least one test | Verified (mutation check) | manual run; 3 tests were strengthened because the bug first went unnoticed |
| Compose stack with default settings: 5 of 12 accepted across both instances; 22 of 22 playground checks | Measured | `scripts/verify-shared-quota.ps1`, `scripts/verify-playground.ps1 -Faults` |
| Compose stack with `LOCAL_FALLBACK`, limit 5, Redis frozen: 100 concurrent requests, 4 accepted (2 per instance), 96 × 429, no 5xx. Restarting app-a during the outage gave the same client 2 more there | Measured | manual run |

Observations before and after, each from one run in containers (2 CPUs per app):

| Situation | Before | After |
| --- | --- | --- |
| Frozen Redis, 10 requests one after the other | 508–518 ms each | 6–13 ms each, circuit open |
| Redis back after a 40 s outage | 31.3 s until it was used again | 1.1 s |
| Redis back under a new IP address | not within 75 s | at the first request |
| App started while the Redis host drops packets, 100 concurrent requests | last answer after 51.6 s | 3.9 s |

"Before" in the second and fourth rows is an intermediate build of this change,
with the breaker but without the reconnect and first-contact fixes.

**Cost while Redis is healthy:** about 25 ns per call on one thread and about
1.3 µs with 8 threads on one breaker, measured with a small loop, not JMH. Over
HTTP, 4 alternating rounds with and without the breaker showed no consistent
difference (p50 14–71 ms with, 13–22 ms without; the 71 ms was the first round).
Throughput was not benchmarked.

**Not verified:** Redis Cluster and Sentinel failover; more than two instances;
a Redis server clock that jumps during an outage.

## Spring Boot starter (2026-12-21)

Environment: the same laptop, Docker Desktop, Temurin 21.0.13 and 25.0.5. No
performance was measured.

| Fact | Type | Source |
| --- | --- | --- |
| Full suite: **333 run, 0 failures, 0 skipped** (88 core + 33 redis + 82 starter + 55 service + 75 playground), 60 of them new; 22 moved from the service to the starter | Verified | `mvn clean package` |
| Before the fix, 50 to 58 of about 130 URL spellings per setup reached a protected test endpoint without being counted; after it, 0 of the 88 to 100 that reach one (5 setups: context path, matcher, DispatcherServlet mapping) | Verified | `PathBypassTest`; compares with a twin application without RateGuard. The "before" count includes 3 `*.do` URLs per setup outside the protected paths, which a later version of the test no longer counts |
| One starter jar (same SHA-256) in the independent sample application: 16 of 16 combinations of Spring Boot 4.0.11, 4.1.3, 4.1.4, 4.2.1, Java 21 and 25, in memory and with Redis; 312 tests run, 0 failed, 0 skipped | Verified | `scripts/verify-starter.ps1` |
| The libraries' own tests, recompiled: Spring Boot 4.0.11 and 4.1.3 on JDK 21, 4.2.1 on JDK 25, all pass (two fewer on 4.2, which has no Ant path matcher) | Verified | manual run in copies of the project |
| Before the fix, an unprotected endpoint reached protected code 5 times out of 5 at a limit of 2 through an async dispatch or a forward from an exception handler, and includes and forwards from error pages were not counted either; plain and nested forwards already were. After it: 2 of 5 on every route, charged once, also with the filter registered twice | Verified | `InternalDispatchTest` in the sample application |
| The tests catch the bugs they target: 24 of 24 planted bugs, 1 after a test was added for it | Verified (mutation check) | manual run |
| Redis over TLS with a private certificate from the host's SSL bundle; without the bundle the connection is refused | Verified | `HostRedisTest` |
| Compose stack with default settings: 5 of 12 accepted across both instances; 22 of 22 playground checks | Measured | `scripts/verify-shared-quota.ps1`, `scripts/verify-playground.ps1 -Faults` |

## Route policies and client groups (2026-12-21)

Environment: the same laptop, Docker Desktop, Temurin 21.0.13 and 25.0.5. Verified on
the changes on top of `e93a988` before they were committed as `9aa3202` (merged as `208ea9f`, PR #10).

| Fact | Type | Source |
| --- | --- | --- |
| Full suite: **418 run, 0 failures, 0 skipped** (90 core + 33 redis + 165 starter + 55 service + 75 playground), 85 of them new | Verified | `mvn clean test` |
| Without policies, the Redis key, the headers and the metric tags are those of 1.0 (key compared with `RedisFixedWindowRateLimiter.redisKey`); policies and groups get keys of their own (`<prefix>:p:<policy>:<group>:...`) | Verified | `PolicyRedisTest`, `OrdersRedisTest` |
| 16 of 16 URL spellings that reach a strict endpoint are limited by its policy; forwards, includes, async and error dispatches from a lenient route and a filter registered three times charge each policy at most once per request | Verified | `PolicyHttpTest` |
| Before the fix, with several policies, a forward from a lenient route reached a strict one without its policy being checked (Spring's `OncePerRequestFilter` skips nested dispatches) | Verified (planted bug) | `PolicyHttpTest` |
| Group headers, cookies and query parameters don't change the quota; an unknown group gets the default quota, is counted, and is logged without its name | Verified | `PolicyHttpTest`, `PoliciesTest` |
| Two instances share policy and group quotas through Redis; one circuit breaker for all of them; FAIL_OPEN and LOCAL_FALLBACK per policy and group; local fallback state bounded by one shared `max-clients` | Verified | `PolicyRedisTest` |
| The tests catch the bugs they target: 25 of 25 planted bugs, 2 after a test was added for them | Verified (mutation check) | manual run in copies of the project |
| Choosing the policies for one request, selecting for each reading: 0.82 to 0.91 µs when the first policy matches (0, 8 or 64 policies), 21.3 µs when the last of 64 matches | Measured (JMH) | `benchmarks/results/policy-selection/20261221-120510` |
| Selecting once if both readings are the same plain text: half the allocation in every session (e.g. 11,296 to 5,672 B per call with 64 policies); time not reproducible on this laptop (the same code varied up to 6 times between sessions; in 2 of 5 the new path was slower) | Measured (JMH) | `benchmarks/results/policy-selection/20261221-145031` |
| Selecting once gives the same policies as selecting twice for over 5,000 generated paths and pairs (escapes, path parameters, dot and empty segments); the same text with `%` or `;` is still selected twice | Verified | `PolicySelectionTest`; 3 of 3 planted bugs caught |
| An application's `ClientGroupResolver` before Spring Security fails startup unless explicitly allowed; after it, or with RateGuard's own API-key groups, startup succeeds | Verified | `PolicyConfigurationTest`; 2 of 2 planted bugs caught |
| One starter jar (same SHA-256) in the independent sample application: 16 of 16 combinations of Spring Boot 4.0.11, 4.1.3, 4.1.4, 4.2.1, Java 21 and 25, in memory and with Redis; 360 tests run, 0 failed, 0 skipped | Verified | `scripts/verify-starter.ps1` |
| The sample application's tests used the system clock with windows that start on whole clock minutes, so a scenario that crossed one got a fresh quota half-way (`InternalDispatchTest`: 1 failure in 248 executions under parallel load). With a clock that jumps 20 s per read, 24 of the 32 `InternalDispatchTest` tests and 2 of the 6 `OrdersTest` tests fail. With RateGuard's clock stopped (`StoppedClock`, checked in each test), 24 of 24 repeated runs across all 8 Spring Boot and Java combinations passed (1,008 tests, 0 failed, 0 skipped) | Verified | `OrdersTest`, `InternalDispatchTest`, `PoliciesTest` |
| Compose stack with default settings (no policies): 5 of 12 accepted across both instances; 22 of 22 playground checks | Measured | `scripts/verify-shared-quota.ps1`, `scripts/verify-playground.ps1 -Faults` |

## Error pages at protected paths (2026-12-23)

Environment: the same laptop, Docker Desktop, Temurin 21.0.13 and 25.0.5, embedded Tomcat.
Verified on the changes on top of `206d777` before they were committed as `0a3f76f` (merged as `4d23277`, PR #14). "Before" is `6f8ca88` with only the new tests added; `206d777` changes
only a test (`HostRedisTest`), not the code under test.

| Fact | Type | Source |
| --- | --- | --- |
| Before the fix, an application's error page at a protected business endpoint (mapped by status code, by exception type, after an asynchronous error, or at `spring.web.error.path` beside the application's own `ErrorController`) ran without an API key and with the quota used up, and wasn't charged: 14 of the 17 new tests fail on `6f8ca88`, and the new sample test too. After it: no key 401 and the endpoint doesn't run; with quota it runs once and is charged once; then 429 and it doesn't run | Verified | `ErrorPageHttpTest` (18 tests), `InternalDispatchTest.anErrorPageOnAProtectedPathIsLimited` |
| A separate test application with 252 scenarios (routes × no key / fresh key / used-up key × configurations): business code ran unchecked or uncharged in 24 on `6f8ca88`, in 0 with the fix; forwards from error pages unchanged (checked); a second run on `6f8ca88` gave the same table | Verified | audit application outside the repository |
| Spring Boot's error controller still renders without a check, also with `/**` protected, below a context path, below a `spring.mvc.servlet.path`, at a custom `spring.web.error.path` under a protected route, and behind Spring Security; asked for directly, the error path is checked; it charges nothing | Verified | `ErrorPageHttpTest` |
| Full suite on JDK 25: **436 run, 0 failures, 0 skipped** (90 core + 33 redis + 183 starter + 55 service + 75 playground), 18 of them new | Verified | `mvn clean install`, `scripts/check-test-reports.py` |
| Libraries on JDK 21: **306 run, 0 failures, 0 skipped**, including the corrected `HostRedisTest` (before PR #13 its TLS test failed in each of 3 runs of this suite, on its 500 ms connection-initialization timeout) | Verified | `mvn clean test -pl rateguard-core,rateguard-redis,rateguard-spring-boot-starter`, `scripts/check-test-reports.py` |
| One starter jar (same SHA-256) in the independent sample application: 16 of 16 combinations of Spring Boot 4.0.11, 4.1.3, 4.1.4, 4.2.1, Java 21 and 25, in memory and with Redis; 368 tests run, 0 failed, 0 skipped | Verified | `scripts/verify-starter.ps1` |
| Compose stack with default settings: 5 of 12 accepted across both instances; 22 of 22 playground checks | Measured | `scripts/verify-shared-quota.ps1`, `scripts/verify-playground.ps1 -Faults` |
