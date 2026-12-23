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
- **Unresolved observation:** in `scripts/verify-starter.ps1`, the Spring
  Boot 4.0.11 / Java 21 / Redis run twice failed at
  `OrdersRedisTest.java:75`, where the first request did not get the
  expected `200`. The status it got was not recorded. Both failures were in
  full 16-combination runs on a busy machine; the same run passed alone and
  in other full runs. The cause is not established, and no timeout or test
  expectation has been changed for it.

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
