# Contributing

RateGuard is a portfolio project maintained by one person. Issues and small
pull requests are welcome.

## Setup

- JDK 25, Maven 3.9+, and Docker. The Testcontainers suites need Docker;
  without it they skip themselves.
- `mvn clean test` should report 436 tests (361 RateGuard, 75
  playground), 0 failures, 0 skipped.
- If you change the scripts that check test reports, run their self-tests
  (Python 3 and PowerShell, no Maven or Docker needed); CI runs them first:
  `python scripts/tests/test_check_test_reports.py -v` and
  `./scripts/tests/test-surefire-reports.ps1`.
- **Resolved timing issue (PR #13):** `HostRedisTest.usesTheHostsSslBundle`
  used to fail on a busy CPU with `Connection initialization timed out after
  500 millisecond(s)`. The JVM's first TLS connection, including TLS setup and
  the handshake, had to finish within RateGuard's 500 ms
  `rateguard.redis.command-timeout`. The test now gives its own TLS
  connections 5 s, and its negative case must fail certificate validation
  (`SSLHandshakeException` with a `CertPathBuilderException` root cause), not
  just any connection failure. Only the test changed: RateGuard's production
  Redis timeouts are still 500 ms by default.
- **Resolved timing issue (sample application):** in
  `scripts/verify-starter.ps1`, the Spring Boot 4.0.11 / Java 21 / Redis run
  sometimes failed at the first request of
  `OrdersRedisTest.routePoliciesAndGroupsAreSharedByAllInstances`, which
  expected `200`. RateGuard connects to Redis on the first protected request,
  and Lettuce gives that connection's initialization the same 500 ms limit as a
  command. With eight sample builds in parallel it took longer in a cold JVM,
  and RateGuard answered `503` (`Connection initialization timed out after 500
  millisecond(s)`) in 2 of 6 Redis runs, both on Spring Boot 4.0.11. With a
  5 s limit under the same load, none of 24 failed this way (3 could not reach
  Docker, see below). It took 61–82 ms alone and 104–282 ms with four builds
  in parallel, as the script runs them. `OrdersRedisTest` now sets
  `rateguard.redis.command-timeout=5s` for its own instances only;
  RateGuard's production default is still 500 ms. In production, the first
  protected request after a start can still get `503` if setting up that
  connection takes longer than the timeout.
- **Failure details:** the sample's assertion messages list each request's
  path, status and time, and the start of the body for answers other than 2xx
  (never headers, which carry API keys). A failed combination keeps its build
  log and Surefire reports in `target/verify-starter-failures/`, which CI
  uploads as an artifact, and the job's annotation names the first failure.
  This doesn't rule out other intermittent failures: with eight builds in
  parallel, Testcontainers sometimes didn't find Docker.

## Pull requests

1. **Branch from `main`** and keep each PR focused on one change.
2. **Tests:** add or update tests for any behaviour change. CI must stay
   green, and CI fails on any skipped test.
3. **No secrets:** don't commit API keys, `.env` files or credentials.
   `.env` is git-ignored; use `.env.example` for placeholders.
4. **Performance claims** need raw evidence in `benchmarks/results/`, a
   row in `docs/EVIDENCE.md`, and the method used. See
   [docs/BENCHMARKS.md](docs/BENCHMARKS.md).
5. **Merging:** PRs are merged with a merge commit, so history is never
   rewritten.
6. **License:** by contributing, you agree that your contributions are
   licensed under the project's [MIT License](LICENSE).

## Reporting problems

Open an issue with steps to reproduce, the expected and actual behaviour,
and your JDK and Docker versions. Don't report security issues in a public
issue: follow [SECURITY.md](SECURITY.md).
