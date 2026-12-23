# Contributing

RateGuard is a finished portfolio project (v1.0.0), but issues and small
pull requests are welcome.

## Setup

- JDK 25, Maven 3.9+, and Docker. The Testcontainers suites need Docker;
  without it they skip themselves.
- `mvn clean test` should report 418 tests (343 RateGuard, 75
  playground), 0 failures, 0 skipped.
- If you change the scripts that check test reports, run their self-tests
  (Python 3 and PowerShell, no Maven or Docker needed); CI runs them first:
  `python scripts/tests/test_check_test_reports.py -v` and
  `./scripts/tests/test-surefire-reports.ps1`.
- **Known timing issue:** `HostRedisTest.usesTheHostsSslBundle` can fail on a
  heavily loaded machine with `Connection initialization timed out after 500
  millisecond(s)`. Its first TLS connection has to finish within RateGuard's
  500 ms fail-fast default. It failed once in three runs with every CPU busy,
  and passed in every unloaded run. It is not a RateGuard defect; a separate
  test-reliability change will address it.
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
