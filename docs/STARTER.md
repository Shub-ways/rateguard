# Using RateGuard in your own Spring Boot application

`rateguard-spring-boot-starter` adds rate limiting to a servlet-based Spring Boot
application through a dependency and configuration. No code to copy.
A complete example: [samples/starter-consumer](../samples/starter-consumer).

## Setup

The starter isn't on Maven Central. Install it into your local Maven repository
(JDK 25 for this build, because the parent project uses it; the result runs on Java 21):

```powershell
mvn -pl rateguard-spring-boot-starter -am -DskipTests clean install
```

`main` builds the current development snapshot, `1.2.0-SNAPSHOT`. For the stable
release, run `git checkout v1.1.0` first; the same command then installs `1.1.0`.

```xml
<dependency>
    <groupId>com.portfolio</groupId>
    <artifactId>rateguard-spring-boot-starter</artifactId>
    <version>1.2.0-SNAPSHOT</version>
</dependency>
```

```yaml
rateguard:
  protected-paths: /api/**        # required
  limit: 100
  window: 60s
  client-identification:
    mode: API_KEY                 # or IP
    api-keys: ${RATEGUARD_API_KEYS}
```

At startup RateGuard logs which paths it protects, and how. Every setting:
[CONFIGURATION.md](CONFIGURATION.md#properties).

**One quota for all instances:** add `spring-boot-starter-data-redis` and set
`rateguard.backend: REDIS`. The address, password and TLS settings come from
`spring.data.redis.*`. Applications on one Redis that use the same
`rateguard.redis.key-prefix`, algorithm and limit share their clients' quotas, so
give each application its own prefix.

## Route policies and client groups

Different routes can have different quotas, and client groups such as `premium` can get
more than others. Everything else stays as described above.

```yaml
rateguard:
  protected-paths: /api/**          # still required
  limit: 100                        # the "default" policy: protected paths that no policy names
  window: 60s
  group-limits:
    premium: { limit: 1000 }        # premium on those paths
  policies:                         # checked in this order: the first match decides
    - name: export
      paths: /api/orders/export, /api/reports/**
      limit: 5
      window: 1h
      group-limits:
        premium: { limit: 50 }
    - name: search
      paths: /api/search/**
      limit: 30
      algorithm: TOKEN_BUCKET       # optional; window and algorithm default to the top-level ones
  client-identification:
    mode: API_KEY
    api-keys: ${RATEGUARD_API_KEYS}                 # the group "default"
    groups:
      premium:
        api-keys: ${RATEGUARD_PREMIUM_KEYS}         # also valid keys
```

**Which policy:** the first policy with a matching pattern, in the order listed; otherwise
the default policy if `protected-paths` matches; otherwise the path isn't limited.
`excluded-paths` wins over every policy. A policy's paths are protected even if
`protected-paths` doesn't name them, so a policy never silently does nothing. Put narrow
policies before broad ones: a policy that an earlier one hides completely fails the startup,
as far as that can be told (patterns ending in `/**`, and patterns without wildcards or
variables). Other overlaps, e.g. `/api/*/x` before `/api/users/*`, are not detected; the
startup log lists the policies in order.

**Which quota:** the client's group chooses the quota within the policy. A group without its
own limit there, an unknown group, and clients in no group get the policy's `limit`. **So
make the default quota the least-privileged one**; RateGuard logs a warning if a group gets
less than the default.

**Groups come only from trusted sources.** RateGuard's own resolver takes the group from the
API key that identified the client; nothing else the client sends (headers, cookies, query
parameters) can change it. For other sources, define a `ClientGroupResolver` bean, for
example one that reads the logged-in user's plan. It decides alone, and it must never take a
group from client input: read its Javadoc. **Such a resolver must run after Spring
Security**: set `rateguard.filter-order` above Spring Security's order (-100, or
`spring.security.filter.order`), e.g. `0`. Otherwise startup fails, because before
authentication all a resolver could go by is what the client sent. Only if the resolver
trusts nothing a client can choose (e.g. a client certificate the server has verified), allow
the earlier position explicitly with
`rateguard.client-identification.allow-group-resolver-before-security=true`; RateGuard then
logs a warning at startup. RateGuard's own API-key groups need neither. A group that it names but no setting knows gets the default quota, is counted in
`rateguard.groups.unknown` and is logged once a minute, without its name.

**Each policy is charged at most once per request**, and a refused request stays refused.
A request can be charged by several policies:

- If its URL as sent and as resolved by the container belong to different policies
  (`/api/search/../admin/x`), both apply, in policy order. A spelling can't pick the
  more generous one.
- If it forwards, includes or dispatches asynchronously to a path of another policy, that one
  is charged too. An endpoint with a generous quota is no way around a strict one.

These checks are not atomic together: if a later policy refuses, the quota that an earlier
one granted stays used. That only affects the client's own quota.

**Redis keys.** The default policy's quota for clients in no group keeps the keys of RateGuard
without policies (`<prefix>:fw:100:60000:{<client>}`), so upgrading keeps the counters. Every
other quota has its own namespace, `<prefix>:p:<policy>:<group>:<algorithm and limits>:{<client>}`,
so two policies with the same numbers still count separately. All instances must use the same
policies. Changing a limit starts new keys, as before; during a rolling update a client can
briefly get the old and the new quota.

**Outages.** One circuit breaker serves all policies, because they share one Redis: an outage is
detected once and cut off for all routes together. `FAIL_CLOSED`, `FAIL_OPEN` and
`LOCAL_FALLBACK` behave as before for each policy. In `LOCAL_FALLBACK` every policy and group
has its own local bucket per client, with the instance's share of that quota.

**Memory and metrics.** In memory, a client has one record per policy and group it used, so
memory grows with *clients × policies they use*. In `LOCAL_FALLBACK`, `max-clients` bounds the
local buckets of all policies and groups together (and must be at least *API keys × policies*).
At most 64 policies and 16 groups are allowed. With policies or groups configured,
`rateguard.requests` gets the tags `policy` and `group`, whose values come from the
configuration only: at most (policies + 1) × ((groups + 1) × 6 + 1) counters. Without, metrics are
unchanged.

**Time per request.** Choosing the policies costs time proportional to the patterns checked
before the first match. Measured with JMH on one laptop (JDK 25, 12 logical CPUs; both URL
readings, no limiter): 0.5–0.9 µs without named policies; 0.8–2.8 µs with 8 policies; with 64
policies of two patterns each, 0.8 µs if the first one matches and about 19–21 µs if a path
is checked against all of them and falls through to the default or matches only the last
one. These figures select a policy for each reading. Now, if both readings are the same text
without `%` or `;` (the usual case), the policy is selected once: that halves the allocation
(e.g. 11,296 to 5,672 bytes with 64 policies), but time on this laptop varied too much between
runs to measure a reliable change. Raw results:
[benchmarks/results/policy-selection](../benchmarks/results/policy-selection); the benchmark is
`PolicySelectionBenchmark`. List frequently used policies first.

**Not in this version:** group limits together with `rateguard.token-bucket.*` (startup fails;
policies with `TOKEN_BUCKET` use `limit` per `window`), several policies applying to one
path on purpose (e.g. a global cap on top of route caps), and an application's own
`RateLimiter` bean together with policies or group limits (startup fails).

## Tested versions

One starter jar, built against Spring Boot 4.1.3, in the sample application:

| Spring Boot | Java 21 | Java 25 |
| --- | --- | --- |
| 4.0.11 | in memory, Redis | in memory, Redis |
| 4.1.3 | in memory, Redis | in memory, Redis |
| 4.1.4 | in memory, Redis | in memory, Redis |
| 4.2.1 | in memory, Redis | in memory, Redis |

Reproduce it with `scripts/verify-starter.ps1`; CI runs it on every change. A combination
passes only if Maven, every test JVM and the application report the intended Java and Spring
Boot versions and the expected test classes ran with nothing skipped. Other
versions are untested. **Not supported:** Spring Boot 3 (other package names),
WebFlux (startup fails with a message), Jedis, and a fixed master/replica list.
Redis Cluster and Sentinel settings are passed on but have not been tried against
real servers. Native images are untested.

## Switching off and overriding

| You want | Do |
| --- | --- |
| No rate limiting | `rateguard.enabled=false`. No RateGuard bean is created and no other setting is needed |
| Your own idea of a client (user, tenant) | Define a `ClientIdentifier` bean |
| Your own limiter | Define a `RateLimiter` bean. It is used as it is, without the circuit breaker. If it throws `RateLimiterUnavailableException`, the failure mode applies |
| Your own filter | Define a `RateLimitFilter` bean, or a `FilterRegistrationBean<RateLimitFilter>`. RateGuard then registers none |
| Another position in the filter chain | `rateguard.filter-order` |
| A controlled clock in tests | Define a `RateGuardClock` bean |

### With Spring Security

By default the filter runs **before** Spring Security (order -100), so password
guessing is limited too. A `ClientIdentifier` that needs the logged-in user must run
after it: set `rateguard.filter-order` to e.g. `0`. Requests that Security refuses are
then **not** limited.

API keys in RateGuard tell clients apart and refuse unknown ones. They don't log a
user in and don't replace Spring Security.

## What it does to your application

- It defines no `Clock`, scheduler or `RedisConnectionFactory` bean and doesn't
  enable `@Scheduled`. Idle clients are removed by a daemon thread of its own.
- With Redis it opens **its own connection** with short timeouts
  (`rateguard.redis.command-timeout` and `connect-timeout`, 500 ms). Yours keeps its
  settings. Your `ClientResourcesBuilderCustomizer` beans are applied to both.
- Without Redis it brings no Redis client, so no Redis health check appears. If you
  add `spring-boot-starter-data-redis`, Spring Boot's own health check reports DOWN
  while Redis is unreachable, as in any application. During an outage this can take
  instances out of service although RateGuard's failure mode handles it; consider
  `management.health.redis.enabled=false`.

## Protected paths

Without `protected-paths` the application doesn't start: a forgotten setting must not
look like protection. It also doesn't start with an unknown `rateguard.*` name in a
configuration file, a value that can't be read, or an exclusion that covers a whole
protected pattern. Spring Boot doesn't report unknown names in *environment variables*, so
check the startup log line there. A window without a unit means milliseconds; below 1 s
RateGuard logs a warning. Patterns are relative to the context path.

A request is limited if its URL matches either as sent or as the servlet container
resolves it. `//api/x`, `/a/../api/x`, `/;a/api/x` and `/%61pi/x` therefore all count
as `/api/x`. In rare cases this limits a little more than the pattern says
(`/api/../about`), never less.

**Forwards, includes and asynchronous dispatches** from an unprotected endpoint to a
protected path count as well, so an unprotected endpoint is no way around the limit. A
request is counted once per [policy](#route-policies-and-client-groups), however often it is
dispatched or however many times the filter is registered. If an endpoint *includes* protected content, that part is left out over the
limit, because an include can't change the page's status. A view below `/WEB-INF/` is not
counted.

**Error pages** are checked by their location. One at an unprotected path is shown without
a check, and what it forwards to or includes is checked as above. One at a protected path,
registered by status code or exception type, is checked like a forward: it needs an
identified client and counts once per request, and without one the client gets 401 or 429
instead of the page. Spring Boot's error controller is the exception, wherever
`spring.web.error.path` puts it: an error dispatch that Spring MVC serves with an
`ErrorController` is shown without a check, so every client still sees the error of its own
request. Asked for directly, the error path is checked like any other path. The handler
decides, not the path: an error path that leads to business functionality exempts nothing.
Don't put business functionality in an `ErrorController` of your own. See
[SECURITY.md](../SECURITY.md#error-pages-from-110-on).

Not covered:

- **Case-insensitive mappings:** patterns are case-sensitive. If you made Spring MVC
  ignore case, `/API/x` is not matched by `/api/**`.
- **Filters that change the path** and run after RateGuard, dispatches to a servlet by its
  name, and code that calls a protected controller method directly.
