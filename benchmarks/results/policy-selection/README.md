# Policy selection (Milestone 5)

`PolicySelectionBenchmark` in `benchmarks/jmh`: the time to choose the rate-limit policies
for one request (both readings of its URL), without any limiter. Not part of
`run-jmh.ps1` or `summarize.py`; the existing results in `../jmh` and `../k6` are unchanged.

```powershell
mvn -DskipTests package
java -jar benchmarks/jmh/target/benchmarks.jar PolicySelectionBenchmark -rf json -rff policy-selection.json
```

Each run folder has the JMH text output, its JSON and `metadata.json` (machine, JDK, commit;
the 2026-12-21 run was taken on an uncommitted working tree on top of `e93a988`).

## Selecting once for identical readings (run `20261221-145031`)

`applicable` is the filter's current code path: if both readings of the URL are the same text
without `%` or `;` (as in every case of this benchmark), the policy is selected once.
`selectBothReadings` is the earlier code path, selecting for each reading. Both were measured
in the same JVM sessions: one full grid (`policy-selection.txt`, `.json`) and four sessions with
the GC profiler on FIRST and LAST (`session-1-gc.txt` to `session-4-gc.txt`; session 1 only with
64 policies).

**Allocation per call, the same in every session (`gc.alloc.rate.norm`):**

| Policies, target | `selectBothReadings` | `applicable` |
| --- | --- | --- |
| 0, FIRST or LAST | 976 B | 512 B |
| 8, FIRST | 1,136 B | 592 B |
| 8, LAST | 2,336 B | 1,192 B |
| 64, FIRST | 1,136 B | 592 B |
| 64, LAST | 11,296 B | 5,672 B |

**Time per call (ns/op), 64 policies, LAST: not reproducible on this machine.**

| Session | `selectBothReadings` | `applicable` |
| --- | --- | --- |
| full grid | 6,568 ± 367 | 10,210 ± 672 |
| 1 | 10,700 ± 2,117 | 5,296 ± 960 |
| 2 | 25,883 ± 992 | 594,920 ± 1,928,545 (outlier) |
| 3 | 31,084 ± 6,350 | 4,700 ± 185 |
| 4 | 10,467 ± 1,130 | 13,083 ± 647 |

The same code took up to 6 times as long from one session to the next (laptop, Windows, no
CPU pinning or fixed frequency), and in two sessions out of five `applicable` was the slower
one. So these runs show half the allocation, but no reliable change in time either way. The
earlier run `20261221-120510` measured `selectBothReadings` only.
