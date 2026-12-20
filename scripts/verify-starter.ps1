<#
.SYNOPSIS
  Installs rateguard-spring-boot-starter once and tests that same jar in the independent sample
  application, for every combination of Spring Boot version, Java version, and with or without Redis.

.DESCRIPTION
  Works in a temporary folder with a Maven repository of its own, so neither your ~/.m2 nor the
  project folder is changed. Needs Docker (for Redis), Maven 3.9+ and the JDKs given in -JavaHomes.
  Works in Windows PowerShell 5.1 and PowerShell 7.

.EXAMPLE
  ./scripts/verify-starter.ps1 -JavaHomes 'C:\jdk-21', 'C:\jdk-25'
#>
param(
    [string[]]$BootVersions = @('4.0.11', '4.1.3', '4.1.4', '4.2.1'),
    [Parameter(Mandatory)][string[]]$JavaHomes,
    [int]$Parallel = 4
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$work = Join-Path ([IO.Path]::GetTempPath()) ("rateguard-starter-" + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$repo = Join-Path $work 'm2'
$mvn = (Get-Command mvn -CommandType Application | Select-Object -First 1).Source
$userRepo = Join-Path $HOME '.m2/repository'
# New files go to $repo; what is already downloaded is read from the usual repository.
$maven = @('-B', '-ntp', "`"-Dmaven.repo.local=$repo`"", "`"-Dmaven.repo.local.tail=$userRepo`"")
$originalJavaHome = $env:JAVA_HOME
New-Item -ItemType Directory -Force $repo | Out-Null

function Start-Maven([string]$folder, [string]$log, [string[]]$arguments) {
    $p = Start-Process $mvn -ArgumentList ($maven + $arguments) -WorkingDirectory $folder -NoNewWindow -PassThru `
        -RedirectStandardOutput $log -RedirectStandardError "$log.err"
    $null = $p.Handle   # otherwise ExitCode stays empty in Windows PowerShell
    $p
}

try {
    $env:JAVA_HOME = $JavaHomes[-1]
    Write-Host "Installing the starter into $repo"
    $install = Start-Maven $root (Join-Path $work 'install.log') @('-DskipTests', '-pl', 'rateguard-spring-boot-starter', '-am', 'install')
    $install.WaitForExit()
    if ($install.ExitCode -ne 0) { Get-Content (Join-Path $work 'install.log') -Tail 30; throw 'The starter could not be installed' }
    $jar = Get-ChildItem (Join-Path $repo 'com/portfolio/rateguard-spring-boot-starter') -Recurse -Filter '*.jar' | Select-Object -First 1
    $hash = (Get-FileHash $jar.FullName).Hash
    Write-Host "Testing $($jar.Name), SHA-256 $hash"

    $runs = foreach ($javaHome in $JavaHomes) { foreach ($boot in $BootVersions) { foreach ($redis in $false, $true) {
        [pscustomobject]@{ Boot = $boot; JavaHome = $javaHome; Redis = $redis; Folder = ''; Process = $null }
    } } }
    $number = 0
    foreach ($run in $runs) {
        while (@($runs | Where-Object { $_.Process -and -not $_.Process.HasExited }).Count -ge $Parallel) { Start-Sleep -Milliseconds 300 }
        $number++
        $run.Folder = Join-Path $work "orders-$number"   # a copy outside the repository
        New-Item -ItemType Directory $run.Folder | Out-Null
        Copy-Item (Join-Path $root 'samples/starter-consumer/pom.xml') $run.Folder
        Copy-Item (Join-Path $root 'samples/starter-consumer/src') $run.Folder -Recurse
        $env:JAVA_HOME = $run.JavaHome
        $arguments = @('test', "-Dspring-boot.version=$($run.Boot)")
        if ($run.Redis) { $arguments += '-Predis' }
        $run.Process = Start-Maven $run.Folder (Join-Path $run.Folder 'build.log') $arguments
    }
    $runs | ForEach-Object { $_.Process.WaitForExit() }

    $failed = $false
    $results = foreach ($run in $runs) {
        $tests = $bad = $skipped = 0
        Get-ChildItem (Join-Path $run.Folder 'target/surefire-reports/TEST-*.xml') -ErrorAction SilentlyContinue | ForEach-Object {
            $suite = ([xml](Get-Content $_.FullName -Raw -Encoding UTF8)).testsuite
            $tests += [int]$suite.tests; $skipped += [int]$suite.skipped
            $bad += [int]$suite.failures + [int]$suite.errors
        }
        # The versions the application itself reports, not the ones that were asked for.
        $evidence = Select-String (Join-Path $run.Folder 'build.log') -Pattern '^EVIDENCE Spring Boot (\S+), Java ([0-9.]+)' |
            Select-Object -First 1
        $bootSeen = if ($evidence) { $evidence.Matches[0].Groups[1].Value } else { '?' }
        $javaSeen = if ($evidence) { $evidence.Matches[0].Groups[2].Value } else { '?' }
        $ok = $run.Process.ExitCode -eq 0 -and $tests -gt 0 -and $bad -eq 0 -and $skipped -eq 0 -and $bootSeen -eq $run.Boot
        if (-not $ok) {
            $failed = $true
            Write-Host "---- failed: Spring Boot $($run.Boot), $($run.JavaHome), Redis $($run.Redis)"
            Select-String (Join-Path $run.Folder 'build.log') -Pattern '^\[ERROR\]' | Select-Object -First 15 | ForEach-Object { Write-Host $_.Line }
        }
        [pscustomobject]@{ 'Spring Boot' = $bootSeen; Java = $javaSeen; Redis = $run.Redis
            Executed = $tests - $skipped; Failed = $bad; Skipped = $skipped; Result = $(if ($ok) { 'PASS' } else { 'FAIL' }) }
    }
    $results | Format-Table -AutoSize | Out-String -Width 120 | Write-Host
    if ((Get-FileHash $jar.FullName).Hash -ne $hash) { throw 'The starter jar changed during the test' }
    if ($failed) { throw 'Some combinations failed' }
    Write-Host "All $(@($runs).Count) combinations passed with the same jar."
} finally {
    $env:JAVA_HOME = $originalJavaHome
    @($runs) | Where-Object { $_ -and $_.Process -and -not $_.Process.HasExited } | ForEach-Object { $_.Process.Kill() }
    Remove-Item $work -Recurse -Force -ErrorAction SilentlyContinue
}
