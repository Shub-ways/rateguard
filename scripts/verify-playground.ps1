<#
.SYNOPSIS
  Verifies the optional playground against the running Docker Compose stack.

.DESCRIPTION
  Start the stack first:  docker compose --profile playground up --build -d
  Every check goes through the real path: playground -> nginx -> app-a / app-b -> Redis.

  With -Faults it also stops Redis, one app and nginx, and pauses nginx, to check how outages
  are reported, then starts them again. Use that only on a stack nobody else is using.

  Exits with 1 if any check fails.

.EXAMPLE
  ./scripts/verify-playground.ps1 -Faults
#>
param(
    [string]$Playground = "http://localhost:8090",
    [int]$WindowSeconds = 60,
    [switch]$Faults
)

$script:failed = 0
function Check([string]$Name, [bool]$Ok, $Seen) {
    if (-not $Ok) { $script:failed++ }
    "{0}  {1}{2}" -f $(if ($Ok) { "PASS" } else { "FAIL" }), $Name, $(if ("$Seen") { "  [$Seen]" })
}

$script:everything = New-Object System.Text.StringBuilder   # all output, searched for keys at the end
function Invoke-Playground([string]$Path, $Body, [string[]]$Extra = @()) {
    $curl = @("-s", "-i", "-m", "30") + $Extra
    if ($null -ne $Body) {
        $curl += @("-H", "X-Playground-Request: 1", "-H", "Content-Type: application/json", "--data-binary", "@-")
        $raw = ($Body | ConvertTo-Json -Compress) | & curl.exe @curl "$Playground$Path"
    } else {
        $raw = & curl.exe @curl "$Playground$Path"
    }
    $text = $raw -join "`n"
    [void]$script:everything.AppendLine($text)
    $split = $text.IndexOf("`n`n")
    $content = if ($split -ge 0) { $text.Substring($split + 2) } else { "" }
    $json = $null
    if ($content.StartsWith("{")) { $json = $content | ConvertFrom-Json }
    [pscustomobject]@{ Status = [int]($text -split ' ')[1]; Json = $json; Text = $content }
}
function Invoke-Run([string]$Client, [int]$Count, [int]$Concurrency) {
    (Invoke-Playground "/playground/api/runs" @{ client = $Client; count = $Count; concurrency = $Concurrency }).Json
}
function Get-Header($Result, [string]$Name) { ($Result.headers | Where-Object name -eq $Name | Select-Object -First 1).value }
function Get-RedisKeys { @(docker compose exec -T redis redis-cli --scan --pattern 'rateguard:*') }
function Wait-Window([int]$SecondsNeeded) {
    $t = docker compose exec -T redis redis-cli TIME
    $left = $WindowSeconds - ([long]$t[0] % $WindowSeconds)
    if ($left -lt $SecondsNeeded) { "Waiting $left s for a fresh window..."; Start-Sleep -Seconds ($left + 1) }
}
# Switches to a fresh identity, waiting if every spare one was used recently.
function Reset-Client([string]$Client) {
    $r = Invoke-Playground "/playground/api/clients/$Client/reset" @{}
    if ($r.Status -eq 409 -and $r.Json.retryAfterSeconds) {
        Write-Host "Waiting $($r.Json.retryAfterSeconds) s for a rested identity..."
        Start-Sleep -Seconds $r.Json.retryAfterSeconds
        $r = Invoke-Playground "/playground/api/clients/$Client/reset" @{}
    }
    $r
}

"--- Page and protections"
$page = Invoke-Playground "/"
Check "page is served" ($page.Status -eq 200 -and $page.Text -match "RateGuard Playground")
$config = (Invoke-Playground "/playground/api/config").Json
Check "two or more clients" ($config.clients.Count -ge 2) ($config.clients.name -join ", ")
Check "foreign Host refused" ((Invoke-Playground "/" $null @("-H", "Host: evil.example")).Status -eq 403)
Check "foreign Origin refused" ((Invoke-Playground "/playground/api/runs" @{ client = "client-a"; count = 1; concurrency = 1 } @("-H", "Origin: http://evil.example")).Status -eq 403)
Check "caller-supplied URL refused" ((Invoke-Playground "/playground/api/runs" @{ client = "client-a"; count = 1; concurrency = 1; url = "http://redis:6379" }).Status -eq 400)
Check "burst above the maximum refused" ((Invoke-Playground "/playground/api/runs" @{ client = "client-a"; count = 1000; concurrency = 1 }).Status -eq 400)
$bindings = docker compose port playground 8090
Check "published on loopback only" ("$bindings" -like "127.0.0.1:*") $bindings

"--- Shared quota through nginx, both instances and Redis"
[void](Reset-Client "client-a"); [void](Reset-Client "client-b")
Wait-Window 12
$a = Invoke-Run "client-a" 12 1
$limit = $a.limit
Check "sequential burst: exactly the limit accepted" ($a.statusCounts.'200' -eq $limit -and $a.statusCounts.'429' -eq 12 - $limit) "200: $($a.statusCounts.'200'), 429: $($a.statusCounts.'429'), limit: $limit"
Check "both instances answered" ($a.instances.'app-a' -gt 0 -and $a.instances.'app-b' -gt 0) "app-a: $($a.instances.'app-a'), app-b: $($a.instances.'app-b')"
$remaining = @($a.results | Where-Object status -eq 200 | ForEach-Object { Get-Header $_ "X-RateLimit-Remaining" })
Check "Remaining counts down across instances" (($remaining -join ",") -eq ((($limit - 1)..0) -join ",")) ($remaining -join ",")
Check "429 carries Retry-After" ([int](Get-Header $a.results[-1] "Retry-After") -ge 1) (Get-Header $a.results[-1] "Retry-After")
$b = Invoke-Run "client-b" 20 5
Check "parallel burst of an independent client: exactly the limit accepted" ($b.statusCounts.'200' -eq $limit) "200: $($b.statusCounts.'200'), 429: $($b.statusCounts.'429')"

"--- New identity"
$before = Get-RedisKeys
$reset = Reset-Client "client-a"
$fresh = Invoke-Run "client-a" 1 1
Check "fresh quota" ((Get-Header $fresh.results[0] "X-RateLimit-Remaining") -eq $limit - 1) "identity $($reset.Json.identity)"
$b = Invoke-Run "client-b" 1 1
Check "other client still limited" ($b.statusCounts.'429' -eq 1)
$after = Get-RedisKeys
Check "no Redis key deleted" (@($before | Where-Object { $_ -notin $after }).Count -eq 0) "$($before.Count) before, $($after.Count) after"

if ($Faults) {
    "--- Outages"
    docker compose stop redis 2>$null
    $r = Invoke-Run "client-a" 2 1
    Check "Redis down: backend's own 503" ($r.statusCounts.'503' -eq 2 -and $r.results[0].body -match "rate_limiter_unavailable") "Retry-After: $(Get-Header $r.results[0] 'Retry-After')"
    docker compose start redis 2>$null
    for ($i = 0; $i -lt 15; $i++) { Start-Sleep 1; $r = Invoke-Run "client-a" 1 1; if ($r.statusCounts.'200') { break } }
    Check "Redis back: enforcement resumes" ($r.statusCounts.'200' -eq 1 -and $null -ne (Get-Header $r.results[0] "X-RateLimit-Remaining"))

    docker compose stop app-b 2>$null
    $r = Invoke-Run "client-a" 2 1
    $bad = @($r.results | Where-Object { $_.status -ne 200 -and $_.status -ne 429 })
    Check "one instance down: failure shown, never attributed to an instance" ($bad.Count -ge 1 -and $null -eq (Get-Header $bad[0] "X-RateGuard-Instance")) (($r.results | ForEach-Object { "$($_.outcome) $($_.status)" }) -join ", ")
    docker compose start app-b 2>$null

    docker compose pause proxy 2>$null
    $job = Start-Job { param($u) '{"client":"client-a","count":1,"concurrency":1}' | curl.exe -s -H "X-Playground-Request: 1" -H "Content-Type: application/json" --data-binary '@-' "$u/playground/api/runs" } -ArgumentList $Playground
    $busy = $null
    for ($i = 0; $i -lt 60 -and $job.State -ne "Completed"; $i++) {
        $busy = Invoke-Playground "/playground/api/clients/nobody/reset" @{}   # keeps the loop gentle, uses no run
        $try = Invoke-Playground "/playground/api/clients/client-b/reset" @{}
        if ($try.Json.error -eq "run_in_progress") { $busy = Invoke-Playground "/playground/api/runs" @{ client = "client-b"; count = 1; concurrency = 1 }; break }
        Start-Sleep -Milliseconds 100
    }
    Check "second simultaneous run refused" ($busy.Status -eq 409) $busy.Json.error
    $slow = (Receive-Job $job -Wait -AutoRemoveJob) | ConvertFrom-Json
    Check "unresponsive backend: timeout without a status" ($slow.failures.TIMEOUT -eq 1 -and $null -eq $slow.results[0].status) "$($slow.durationMs) ms"
    docker compose unpause proxy 2>$null

    docker compose stop proxy 2>$null
    $r = Invoke-Run "client-a" 1 1
    # Docker's DNS may need longer than the request timeout to report that a stopped container's name is gone.
    Check "backend gone: failure without a status" ($r.results[0].outcome -in "CONNECTION_FAILED", "TIMEOUT" -and $null -eq $r.results[0].status) $r.results[0].outcome
    docker compose start proxy 2>$null
}

"--- Secrets"
$keys = @((docker compose exec -T playground printenv PLAYGROUND_API_KEYS) -split ',' | Where-Object { $_ })
$logs = (docker compose logs --no-color playground 2>&1 | Out-String)
$leaks = @($keys | Where-Object { $script:everything.ToString().Contains($_) -or $logs.Contains($_) })
Check "no key in any response or in the playground's log" ($keys.Count -ge 3 -and $leaks.Count -eq 0) "$($keys.Count) keys checked"

""
if ($script:failed) { "$($script:failed) check(s) FAILED"; exit 1 }
"All checks passed"
