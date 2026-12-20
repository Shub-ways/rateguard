# API playground

An optional, localhost-only web page that sends **real** requests to a running
RateGuard and shows the status, headers, body and answering instance of each
one. RateGuard doesn't depend on it, and a plain `docker compose up` neither
builds nor starts it.

```mermaid
flowchart LR
    B[Browser] -->|"client name, count, concurrency"| P["playground<br/>127.0.0.1:8090<br/>holds the API keys"]
    P -->|"fixed GET + X-API-Key"| N[nginx] --> A[app-a] & C[app-b] --> R[(Redis)]
```

## Running it

Put at least 3 random keys (8 is comfortable) in `PLAYGROUND_API_KEYS` in your
`.env`. Don't reuse keys from `RATEGUARD_API_KEYS`. Then:

```powershell
mvn -DskipTests clean package
docker compose --profile playground up --build -d      # http://localhost:8090
./scripts/verify-playground.ps1 -Faults                # optional; briefly stops Redis, app-b and nginx
docker compose --profile playground down
```

Compose adds these keys to the ones the apps accept. If a port is taken, set
`RATEGUARD_PORT` or `PLAYGROUND_PORT`.

## What the results mean

- **Nothing is simulated.** A row without an HTTP response has no status. It
  says "Timed out", "Could not connect", "Connection lost" or "Not sent".
- **A timeout or lost connection may still have used quota,** because the
  request may have reached RateGuard.
- **More successes than the limit can be correct** when a burst crosses a
  window boundary. The page says so if the responses prove that the quota was
  renewed during the run.
- **Retries are manual.** After a 429 or 503, the Retry button unlocks once
  `Retry-After` has passed.
- **New identity** gives a client another key from the pool, so it gets its own
  quota. Nothing is deleted from Redis. A replaced key rests for
  one full window plus 5 s before reuse (65 s by default). Compose takes the
  window from `RATEGUARD_WINDOW` for the apps and the playground alike, so the
  two can't differ. Outside Compose, set the same `RATEGUARD_WINDOW` for both.
  Restarting the playground forgets which keys were resting, so a "new"
  identity may then start with a partly used quota; `Remaining` shows the real
  value.

## Limits

| Limit | Value | When exceeded |
| --- | --- | --- |
| Requests per run / in parallel | 20 / 5 | 400 |
| Simultaneous runs | 1 | 409, never queued |
| Runs per minute, all users together | 20 | 429 with `"source":"playground"` |
| One request / whole run | 3 s / 15 s | reported as timed out / not sent |
| Response body | 16 KiB | discarded; the real status is kept |

The runs-per-minute limit is kept in the playground's own memory. It never
touches Redis or the demonstrated quota.

## Security

- **No proxying.** The browser can send only `client`, `count` and
  `concurrency`; any other field is refused. The URL, method and headers are
  fixed on the server.
- **Keys stay on the server.** They never appear in pages, responses, logs or
  startup errors, and would be removed if a target echoed one back.
- **Localhost only.** The port is published on `127.0.0.1`, and any other
  `Host` is refused, which stops DNS rebinding.
- **Other web sites can't use it.** Runs need a custom header and a matching
  `Origin`. No CORS headers are sent, and the Content-Security-Policy allows
  only the page's own files.
- **Network:** the container can reach nginx, but not Redis or the apps.

It has no login and no TLS. **Don't expose it to a network.**

## One request means one request

Each request consumes quota, so a hidden re-send would falsify the result. By
default, Java's `HttpClient` sends a GET again if the server closes the
connection without answering. In a direct experiment on JDK 25, one `send()`
reached the server twice. The playground therefore sets
`jdk.httpclient.redirects.retrylimit=1` before creating any client, refuses to
run without it, and never follows redirects. `BackendClientTest` and
`StartedApplicationTest` count the requests that arrive at the server.
