# RateGuard

[![CI](https://github.com/Shub-ways/rateguard/actions/workflows/ci.yml/badge.svg)](https://github.com/Shub-ways/rateguard/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/Shub-ways/rateguard)](https://github.com/Shub-ways/rateguard/releases/tag/v1.0.0)
![Java 25](https://img.shields.io/badge/Java-25-blue)
![Spring Boot 4.1](https://img.shields.io/badge/Spring%20Boot-4.1-brightgreen)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow)](LICENSE)

**A distributed API rate limiter in Java and Spring Boot.** Four
rate-limiting algorithms behind one interface. A Redis backend lets any
number of app instances enforce **one shared quota per client**, using a
single atomic Lua script per request.

**Quick links:**
[Quick start](#quick-start-shared-quota-across-two-instances) ·
[Architecture](#architecture) ·
[Case study](docs/CASE-STUDY.md) ·
[Benchmarks](docs/BENCHMARKS.md) ·
[Configuration](docs/CONFIGURATION.md) ·
[Playground](docs/PLAYGROUND.md) ·
[Demo script](docs/DEMO.md) ·
[Security](SECURITY.md)

> **Security notice:** v1.0.0 has three known issues that can let requests reach protected
> paths without RateGuard's API-key and quota checks in some setups. The released service with its default
> configuration is not affected. The fixes are on `main` but not yet in a stable release. See
> [SECURITY.md](SECURITY.md#known-issues-in-100).

## Verified results

| | Result | Context |
| --- | --- | --- |
| **Shared quota** | 1,000 concurrent requests from one client, quota 100: **exactly 100 accepted, 900 rejected** | 2 app instances behind nginx, shared Redis, 6 of 6 k6 trials, 0 errors ([evidence](docs/EVIDENCE.md)) |
| **Performance fix** | Redis-path throughput **+113% to +117%**, p99 latency **−27%** (108 → 79 ms) | One scenario (1 instance + Redis, 50 virtual users), old and new builds alternated in the same session on a 15 W laptop ([case study](docs/CASE-STUDY.md)) |
| **Tests** | **436 automated tests, 0 skipped** (361 for RateGuard, 75 for the optional playground) | Includes Testcontainers tests against real Redis; CI fails if any test is skipped |

Every figure links to committed raw data and its method. Numbers come from
one laptop (i5-1335U, app containers capped at 2 CPUs), so compare ratios,
not absolute values.

## Architecture

```mermaid
flowchart LR
    C[Clients] -->|"X-API-Key"| P[nginx<br/>round robin<br/>no retries]
    P --> A[app-a<br/>Spring Boot]
    P --> B[app-b<br/>Spring Boot]
    subgraph instance [each instance]
        F[RateLimitFilter<br/>401 / 429 / 503] --> L{{RateLimiter}}
    end
    A -.- instance
    B -.- instance
    L -->|"backend=IN_MEMORY"| M[(ConcurrentHashMap<br/>per instance)]
    L -->|"backend=REDIS<br/>1 EVALSHA per request"| R[(Redis 7.4<br/>shared state, TTL keys)]
```

**How it works:**

- **The filter** identifies the client by API key (a missing or unknown key
  gets 401, with no IP fallback). It asks the `RateLimiter` for a decision
  and answers 200, or 429 with `Retry-After`.
- **In memory**, each key's state is updated atomically inside
  `ConcurrentHashMap.compute`. That's fast, but each instance counts on its
  own, so N instances allow N × the limit.
- **In Redis**, one Lua script per request reads, checks, updates and sets the
  expiry in a single atomic step, using Redis server time. All instances
  therefore share one exact quota.
- **If Redis is down**, the service answers 503 (`FAIL_CLOSED`, the default),
  lets requests through (`FAIL_OPEN`), or limits each client inside each
  instance (`LOCAL_FALLBACK`, approximate). A circuit breaker stops requests
  from waiting for a Redis that doesn't answer.

## Algorithms

| Algorithm | In memory | Redis | Burst behaviour |
| --- | :---: | :---: | --- |
| Fixed window | yes | yes | up to 2× limit at a window boundary |
| Sliding-window log | yes | yes | none (exact) |
| Sliding-window counter | yes | no | smoothed approximation |
| Token bucket | yes | yes | up to capacity, then the refill rate |

Trade-offs, complexity and memory per client:
[ALGORITHMS.md](docs/ALGORITHMS.md). Redis design (atomicity, keys, TTL,
clock skew, failure modes): [DISTRIBUTED.md](docs/DISTRIBUTED.md).

## Quick start: shared quota across two instances

Requires Docker, JDK 25 and Maven 3.9+.

```powershell
mvn -DskipTests clean package              # builds the jar the image uses
copy .env.example .env                     # then put your own random keys in .env
docker compose up --build -d               # Redis, app-a, app-b, nginx on :8080
./scripts/verify-shared-quota.ps1 -Requests 12
docker compose down
```

With a limit of 5, the 12 requests alternate between app-a and app-b, and
**exactly 5 succeed in total**. `X-RateLimit-Remaining` counts down 4 → 0
across both instances. With the in-memory backend, up to 10 would succeed.
To simulate an outage, `docker compose stop redis` gives 503s, and
`docker compose start redis` restores normal behaviour.

**Optional web playground.** `docker compose --profile playground up --build -d`
adds a localhost-only page that sends real bursts through nginx and shows each
response. Setup and security: [PLAYGROUND.md](docs/PLAYGROUND.md).

**In your own application.** The [Spring Boot starter](docs/STARTER.md) adds the same
rate limiting to any servlet-based Spring Boot 4 application through a dependency and a
few lines of YAML. Tested with 4.0, 4.1 and 4.2 on Java 21 and 25
([exact versions](docs/STARTER.md#tested-versions)).

Running a single instance without Docker, every property, HTTP status codes
and metrics: [CONFIGURATION.md](docs/CONFIGURATION.md).

## Repository layout

| Path | Contents |
| --- | --- |
| `rateguard-core` | Algorithms, `RateLimiter`, `RateLimitResult`. Plain Java, no dependencies |
| `rateguard-redis` | Redis fixed window, sliding-window log and token bucket (Lua). Spring Data Redis, no Spring Boot |
| `rateguard-spring-boot-starter` | Filter, client identification, failure policy, metrics and their auto-configuration, for servlet-based Spring Boot 4 applications (verified with embedded Tomcat; WebFlux is not supported) ([guide](docs/STARTER.md)) |
| `rateguard-service` | Runnable Spring Boot 4.1 service that uses the starter |
| `rateguard-playground` | Optional localhost-only web page that sends real requests to RateGuard |
| `samples/starter-consumer` | Independent application that uses the starter |
| `benchmarks/` | JMH and k6 harnesses, raw results and summarizer ([README](benchmarks/README.md)) |
| `compose.yaml`, `deploy/` | Docker Compose stack and nginx config |
| `docs/` | Design, evidence, benchmarks, case study, configuration, demo script |

## Tests

```powershell
mvn clean test     # RateGuard: 90 core + 33 redis + 183 starter + 55 service = 361; playground: 75
./scripts/verify-starter.ps1 -JavaHomes <jdk-21>, <jdk-25> -JavaVersions 21, 25    # one starter jar in the sample application, 16 combinations
```

- **Core:** contract tests run against all 4 algorithms, including exact
  `Retry-After` and a linearizability replay (8 threads × 2,000 requests).
- **Service:** MockMvc tests and real-Tomcat concurrency tests.
- **Starter:** switching on, off and overriding; the host application's clock, scheduling
  and Redis connection stay as they are; order with Spring Security; about 100 spellings of
  protected URLs per setup, each checked against a twin application without RateGuard.
- **With Docker (Testcontainers):**
  - the Redis limiters make the same decisions as the in-memory ones on
    3,000 random requests;
  - 2 real instances on one Redis accept exactly 100 of 1,000 concurrent
    requests;
  - Redis down at startup, frozen or cut off under traffic, and back again:
    circuit breaker, local fallback, used-up quotas that stay used up, a new Redis IP address.
- **Playground:** faults, limits, browser protections and key secrecy, plus a
  run against 2 real RateGuard processes and a real Redis.
- **Without Docker,** the Testcontainers tests skip themselves. CI has Docker
  and fails if anything is skipped.

## Design decisions

- **Rich result, not a boolean.** `RateLimitResult(allowed, limit,
  remaining, retryAfter)` maps directly onto the HTTP headers.
- **One swap point for backends.** The filter only knows the `RateLimiter`
  interface, and switching to Redis is a configuration value.
- **Fail closed on identity.** API-key mode never falls back to IP.
- **An infrastructure failure is not a rate-limit violation.** Redis
  outages produce 503 or a pass-through, and health probes stay up. A 429
  always means that a limiter counted the requests, Redis or the local
  fallback.
- **Injectable `java.time.Clock` everywhere,** so time-dependent tests are
  deterministic.
- **Evidence over claims.** Every published number is recomputed from
  committed raw files ([EVIDENCE.md](docs/EVIDENCE.md)).

## Limitations

This is a portfolio project:

- **Untested setups:** a single Redis node only (no Cluster or replica
  failover tested).
- **TLS:** the Docker Compose demo uses no TLS anywhere. Redis over TLS through
  Spring Boot's `spring.data.redis.ssl.*` settings (an SSL bundle) is covered by
  an automated test against a single TLS-only Redis node.
- **API keys** are a static list from an environment variable.
- **Sliding-window counter** runs in memory only. The Redis sliding-window log
  stores one entry per accepted request, so its limit is capped at 10,000. Its
  throughput hasn't been benchmarked.
- **Benchmarks** come from a laptop.

Security notes: [CONFIGURATION.md § Security considerations](docs/CONFIGURATION.md#security-considerations).
Reporting and known issues: [SECURITY.md](SECURITY.md).
Release notes: [CHANGELOG.md](CHANGELOG.md).
Contributing: [CONTRIBUTING.md](CONTRIBUTING.md).

## License

[MIT](LICENSE) © 2026 Shubham Kumar.

Third-party dependencies keep their own licenses. Spring Boot, Spring Data
Redis and Lettuce are Apache-2.0 or MIT. JMH, which is used only by the
benchmark module and not shipped with the service, is GPL-2.0 with the
Classpath Exception.
