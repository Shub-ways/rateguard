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

```xml
<dependency>
    <groupId>com.portfolio</groupId>
    <artifactId>rateguard-spring-boot-starter</artifactId>
    <version>1.1.0-SNAPSHOT</version>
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

## Tested versions

One starter jar, built against Spring Boot 4.1.3, in the sample application:

| Spring Boot | Java 21 | Java 25 |
| --- | --- | --- |
| 4.0.11 | in memory, Redis | in memory, Redis |
| 4.1.3 | in memory, Redis | in memory, Redis |
| 4.1.4 | in memory, Redis | in memory, Redis |
| 4.2.1 | in memory, Redis | in memory, Redis |

Reproduce it with `scripts/verify-starter.ps1`; CI runs it on every change. Other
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
request is counted once, however often it is dispatched or however many times the filter is
registered. If an endpoint *includes* protected content, that part is left out over the
limit, because an include can't change the page's status. Showing an error page is never
counted, nor is a view below `/WEB-INF/`.

Not covered:

- **Case-insensitive mappings:** patterns are case-sensitive. If you made Spring MVC
  ignore case, `/API/x` is not matched by `/api/**`.
- **Filters that change the path** and run after RateGuard, dispatches to a servlet by its
  name, and code that calls a protected controller method directly.
