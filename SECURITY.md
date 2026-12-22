# Security policy

RateGuard is a portfolio project maintained by one person. Reports are welcome
and will be answered, but there is no guaranteed response time.

## Supported versions

| Version | Security fixes |
| --- | --- |
| `main` | Yes. Fixes land here first |
| 1.1.0 (not yet released) | Will contain every fix below |
| 1.0.0 | **No.** Affected by both issues below; upgrade to 1.1.0 once it is released |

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

Both are fixed on `main` by commit `495629e` (merged as `e93a988`,
2026-12-21), but **no stable release contains the fix yet**. They will be
released in 1.1.0.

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

### Who is affected

Verified on 1.0.0 with the embedded Tomcat, Spring Boot 4.1.3; the same checks
are refused on `main`:

| Configuration | Affected |
| --- | --- |
| The 1.0.0 service as released: only its Spring MVC controller, default path matching | **No.** The spellings reach no handler (404); the controller can't be reached unchecked |
| Spring MVC with `spring.mvc.pathmatch.matching-strategy=ant_path_matcher` | **Yes**, issue 1 |
| Any servlet other than Spring MVC's, mapped below a protected path | **Yes**, issue 1, with either matching strategy |
| Application code that includes, dispatches asynchronously, or forwards from an exception handler or error page to a protected path | **Yes**, issue 2 |
| Percent-encoded spellings, plain forwards | No |

By design, in every version, an error page whose own location is a protected
path is shown without a check: the application chooses that page, and showing
it is not a request for the path. Error pages that *forward* to a protected path
are checked from 1.1.0 on.

RateGuard 1.0.0 was published as a runnable service, not as a library, so only
modified copies or forks of the service can contain the affected handlers.
Backend (memory or Redis) and failure mode make no difference.

**Not verified:** servlet containers other than Tomcat, applications with a
context path, and whether a reverse proxy in front changes the outcome.

### What to do

- Use `main` at or after `e93a988`, or 1.1.0 once released.
- Until then, on 1.0.0: serve protected paths only from Spring MVC controllers
  with the default path matching, and don't include, asynchronously dispatch or
  forward from exception handlers or error pages to protected paths. Don't rely
  on RateGuard's API-key check as the only access control for anything else.

## Documented limitations (not vulnerabilities)

API keys from an environment variable, plain SHA-256 key digests, no TLS, an
unauthenticated Redis in the Compose demo, `FAIL_OPEN` and `IP` mode trade-offs
are design choices described in
[CONFIGURATION.md § Security considerations](docs/CONFIGURATION.md#security-considerations).
