# Security policy

RateGuard is a portfolio project maintained by one person. Reports are welcome
and will be answered, but there is no guaranteed response time.

## Supported versions

| Version | Security fixes |
| --- | --- |
| `main` | Yes. Fixes land here first |
| 1.1.0 (not yet released) | Will contain every fix below |
| 1.0.0 | **No.** Affected by all three issues below; upgrade to 1.1.0 once it is released |

## Reporting a vulnerability

Please report privately through GitHub's private vulnerability reporting,
not in a public issue:

- Open <https://github.com/Shub-ways/rateguard/security/advisories/new>, or
  choose **Report a vulnerability** on the repository's **Security** tab.
  A GitHub account is needed.
- Describe the affected version or commit, the configuration, and the impact.

The report stays visible only to you and the maintainer until an advisory is
published.

## Known issues in 1.0.0

Issues 1 and 2 are fixed on `main` by commit `495629e` (merged as `e93a988`,
PR #9, 2026-12-21). Issue 3 also affects `main` before merge commit `4d23277`
and is fixed by commit `0a3f76f` (merged as `4d23277`, PR #14, 2026-12-23).
**No stable release contains these fixes yet**; they will be released in
1.1.0.

### 1. Protected paths reachable through non-canonical URL spellings

RateGuard 1.0.0 decided whether a request is protected from the raw request
URI. The servlet container normalises some spellings of a path, for example
repeated slashes, dot segments and path parameters, before choosing the
handler. Such a request could reach a handler under a protected path while
RateGuard treated it as unprotected.

**Impact:** the request bypassed RateGuard's **API-key identification and quota
enforcement**: it was not counted, and in `API_KEY` mode no valid key was
required. An application that relied on RateGuard's API-key check as the only
access control for such a handler served it without a key. Authentication that
the application performs itself, such as Spring Security, is a separate check
and is not switched off by these issues.

### 2. Internal dispatches to protected paths not checked

When an unprotected endpoint reached a protected path by an **include**, an
**asynchronous dispatch**, a **forward from an exception handler**, or a
**forward made by an error page**, RateGuard 1.0.0 did not check the request.
A plain forward was already checked.

**Impact:** the same as issue 1, for the dispatched handler.

### 3. Error pages located at protected paths not checked

An application can register its own error pages, by status code or exception
type, and can place one at a protected path, such as a business endpoint that
also serves as an error page. RateGuard 1.0.0, and `main` before `4d23277`,
showed the first error page of every request without a check, whatever its
location. Any request that ended in that error, including one to an unprotected
or nonexistent path, ran the handler at the error page's location.

**Impact:** the same as issue 1, for that handler: it ran without a valid API
key and beyond the quota, and was not counted.

Only applications whose own error-page mappings point at a protected path are
affected. Spring Boot's default error page (`/error`) and error pages at
unprotected paths are not.

### Who is affected

Verified on 1.0.0 with the embedded Tomcat, Spring Boot 4.1.3; the same checks
are refused on `main`:

| Configuration | Affected |
| --- | --- |
| The 1.0.0 service as released: only its Spring MVC controller, default path matching | **No.** The spellings reach no handler (404); the controller can't be reached unchecked |
| Spring MVC with `spring.mvc.pathmatch.matching-strategy=ant_path_matcher` | **Yes**, issue 1 |
| Any servlet other than Spring MVC's, mapped below a protected path | **Yes**, issue 1, with either matching strategy |
| Application code that includes, dispatches asynchronously, or forwards from an exception handler or error page to a protected path | **Yes**, issue 2 |
| An error page of the application's own (a servlet container error-page mapping by status or exception) located at a protected path | **Yes**, issue 3, also on `main` before `4d23277` |
| Only Spring Boot's own error controller, at `/error` or at another `spring.web.error.path` | No |
| Percent-encoded spellings, plain forwards | No |

### Error pages from 1.1.0 on

An error page at a protected path is checked like a forward to that path: it
needs an identified client, counts against the quota of the matching policy
(at most once per request, together with the request that failed), and is
refused with 401 or 429 otherwise. A refusal is written directly and never
starts another error page, so it can't loop. Error pages at unprotected paths,
and anything they forward to or include, are checked as before.

The one exception is the **framework's error handler**: an error dispatch that
Spring MVC's `DispatcherServlet` serves with an `ErrorController`, which is
Spring Boot's `BasicErrorController` or an application's replacement. It is shown
without a check wherever it is, even with everything protected. Without the
exception, a client without a key or over its quota would not see the error
response of its own request, and could exhaust its quota by causing errors. The
decision is made from the handler Spring MVC selects for the dispatch, not from
the configured error path, so pointing `spring.web.error.path` at a business
endpoint exempts nothing. Requested directly, the error path is checked like any
other protected path.

Remaining limitations:

- An application's own `ErrorController` is trusted like Spring Boot's. Don't
  put business functionality in one.
- If the `DispatcherServlet` is registered under a name other than its bean
  name, or Spring MVC is absent, no handler is recognised and every error page
  on a protected path is checked, including Spring Boot's.
- Verified only with the embedded Tomcat. The `ErrorPageFilter` used when a
  Spring Boot application is deployed as a WAR was not tested.

RateGuard 1.0.0 was published as a runnable service, not as a library, so only
modified copies or forks of the service can contain the affected handlers.
Backend (memory or Redis) and failure mode make no difference.

**Not verified:** servlet containers other than Tomcat, and whether a reverse
proxy in front changes the outcome. With a context path, the fixes for issues 1
and 3 are covered by regression tests (`PathBypassTest`, `ErrorPageHttpTest`),
and issue 3 was also confirmed on an affected version. Whether issues 1 and 2
affect 1.0.0 with a context path, and the fix for issue 2 with one, were not
verified.

### What to do

- Use 1.1.0 once released.
- Until then: serve protected paths only from Spring MVC controllers with the
  default path matching; don't include, asynchronously dispatch or forward from
  exception handlers or error pages to protected paths; and don't register error
  pages at protected paths. Don't rely on RateGuard's API-key check as the only
  access control for anything else.

## Documented limitations (not vulnerabilities)

API keys from an environment variable, plain SHA-256 key digests, no TLS, an
unauthenticated Redis in the Compose demo, `FAIL_OPEN` and `IP` mode trade-offs
are design choices described in
[CONFIGURATION.md § Security considerations](docs/CONFIGURATION.md#security-considerations).
