<#
.SYNOPSIS
  Installs rateguard-spring-boot-starter once and tests that same jar in the independent sample
  application, for every combination of Spring Boot version, Java version, and with or without Redis.

.DESCRIPTION
  Works in a temporary folder with a Maven repository of its own, so neither your ~/.m2 nor the
  project folder is changed. Needs Docker (for Redis), Maven 3.9+ and the JDKs given in -JavaHomes.
  Works in Windows PowerShell 5.1 and PowerShell 7.

  A combination passes only if it ran on the intended versions: Maven (and so the compiler), every
  test JVM and the application itself must report the Java of its JDK, whose feature version must be
  the one given in -JavaVersions, and the application must report the intended Spring Boot version.
  It must also run the expected test classes, with no failure, error or skipped test.

  A failed combination keeps its build log and Surefire reports in
  target/verify-starter-failures/<date-time>/ of the project; the temporary folder is deleted.

.EXAMPLE
  ./scripts/verify-starter.ps1 -JavaHomes 'C:\jdk-21', 'C:\jdk-25' -JavaVersions 21, 25
#>
param(
    [string[]]$BootVersions = @('4.0.11', '4.1.3', '4.1.4', '4.2.1'),
    [Parameter(Mandatory)][AllowNull()][AllowEmptyString()][string[]]$JavaHomes,
    # The intended Java feature version of each JDK in -JavaHomes, in the same order.
    [Parameter(Mandatory)][int[]]$JavaVersions,
    [int]$Parallel = 4
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'surefire-reports.ps1')
$root = Split-Path $PSScriptRoot
$work = Join-Path ([IO.Path]::GetTempPath()) ("rateguard-starter-" + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$repo = Join-Path $work 'm2'
$mvn = (Get-Command mvn -CommandType Application | Select-Object -First 1).Source
$userRepo = Join-Path $HOME '.m2/repository'
# New files go to $repo; what is already downloaded is read from the usual repository.
$maven = @('-B', '-ntp', "`"-Dmaven.repo.local=$repo`"", "`"-Dmaven.repo.local.tail=$userRepo`"")
$originalJavaHome = $env:JAVA_HOME
$keptFailures = Join-Path $root ('target/verify-starter-failures/' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
# The test classes each kind of run must execute (the redis profile selects the Redis tests only).
$requiredSuites = @{
    $false = @('com.example.orders.OrdersTest', 'com.example.orders.InternalDispatchTest', 'com.example.orders.PoliciesTest')
    $true  = @('com.example.orders.OrdersRedisTest')
}

function Start-Maven([string]$folder, [string]$log, [string[]]$arguments) {
    # -V prints the Java version Maven, and so the compiler, runs on, and goes on with the build.
    $p = Start-Process $mvn -ArgumentList ($maven + '-V' + $arguments) -WorkingDirectory $folder -NoNewWindow -PassThru `
        -RedirectStandardOutput $log -RedirectStandardError "$log.err"
    $null = $p.Handle   # otherwise ExitCode stays empty in Windows PowerShell
    $p
}

function Get-MavenJava([string]$log) {
    $line = Select-String $log -Pattern '^Java version: ([^,]+),' | Select-Object -First 1
    if ($line) { $line.Matches[0].Groups[1].Value } else { '?' }
}

# Text from a build for the step summary and the public annotation: on one line, at most $max characters, with
# credential-like values and the values of secret-looking environment variables replaced by ***.
function Protect-Text([string]$text, [int]$max = 300) {
    $flat = ($text -replace '\s+', ' ').Trim()
    $flat = $flat -replace '(?i)(authorization\s*[:=]\s*)((bearer|basic|digest|token)\s+)?\S+', '$1***'
    $flat = $flat -replace '(?i)(x-api-key|api[_-]?key|password|passwd|secret|token)(\s*[:=]\s*)\S+', '$1$2***'
    Get-ChildItem env: | Where-Object { $_.Name -match '(?i)token|secret|password|passwd|key|credential|auth' -and
        $_.Value.Length -ge 4 } | ForEach-Object { $flat = $flat.Replace($_.Value, '***') }
    if ($flat.Length -gt $max) { $flat = $flat.Substring(0, $max) + '...' }
    $flat
}

# The first failing test as Maven's summary names it, with its assertion message, e.g.
# "OrdersRedisTest.routePoliciesAndGroupsAreSharedByAllInstances:98 [instance a [/api/orders/export 503 in ...]]".
function Get-FirstFailure([string]$log) {
    $line = Select-String $log -Pattern '^\[ERROR\]   (\S.*)$' | Select-Object -First 1
    if ($line) { Protect-Text $line.Matches[0].Groups[1].Value }
}

# Copies a failed combination's build log and Surefire reports out of the temporary folder before it is deleted.
function Save-FailedRun($run, [string]$name) {
    $target = Join-Path $keptFailures $name
    New-Item -ItemType Directory -Force $target | Out-Null
    foreach ($file in 'build.log', 'build.log.err') {
        $source = Join-Path $run.Folder $file
        if (Test-Path $source) { Copy-Item $source $target }
    }
    $reports = Join-Path $run.Folder 'target/surefire-reports'
    if (Test-Path $reports) { Copy-Item $reports $target -Recurse }
    $target
}

# A JDK as its release file describes it. An empty or wrong path would make Maven quietly use another Java.
function Get-Jdk([string]$javaHome, [int]$intended) {
    if ([string]::IsNullOrWhiteSpace($javaHome)) { throw "No JDK path given for Java $intended (is the variable set?)" }
    $release = Join-Path $javaHome 'release'
    $java = @('bin/java.exe', 'bin/java') | ForEach-Object { Join-Path $javaHome $_ } | Where-Object { Test-Path $_ } |
        Select-Object -First 1
    if (-not (Test-Path $release) -or -not $java) { throw "Not a JDK: '$javaHome'" }
    $line = Select-String $release -Pattern '^JAVA_VERSION="([^"]+)"' | Select-Object -First 1
    if (-not $line) { throw "No JAVA_VERSION in $release" }
    $version = $line.Matches[0].Groups[1].Value
    $feature = [int](($version -split '[.+-]')[0])
    if ($feature -ne $intended) { throw "'$javaHome' is Java $version, not the intended Java $intended" }
    [pscustomobject]@{ Home = (Resolve-Path $javaHome).Path; Version = $version; Feature = $feature }
}

try {
    if ($JavaHomes.Count -ne $JavaVersions.Count) { throw "Give one -JavaVersions entry per -JavaHomes entry" }
    if (@($JavaVersions | Select-Object -Unique).Count -ne $JavaVersions.Count) { throw "-JavaVersions has duplicates" }
    if (@($BootVersions | Select-Object -Unique).Count -ne $BootVersions.Count) { throw "-BootVersions has duplicates" }
    $jdks = @(for ($i = 0; $i -lt $JavaHomes.Count; $i++) { Get-Jdk $JavaHomes[$i] $JavaVersions[$i] })
    if (@($jdks.Home | Select-Object -Unique).Count -ne $jdks.Count) { throw "Two -JavaHomes entries are the same JDK" }
    $jdks | ForEach-Object { Write-Host "Java $($_.Feature): $($_.Version) in $($_.Home)" }

    New-Item -ItemType Directory -Force $repo | Out-Null
    $env:JAVA_HOME = $jdks[-1].Home
    Write-Host "Installing the starter into $repo"
    $installLog = Join-Path $work 'install.log'
    $install = Start-Maven $root $installLog @('-DskipTests', '-pl', 'rateguard-spring-boot-starter', '-am', 'install')
    $install.WaitForExit()
    if ($install.ExitCode -ne 0) { Get-Content $installLog -Tail 30; throw 'The starter could not be installed' }
    $builtWith = Get-MavenJava $installLog
    if ($builtWith -ne $jdks[-1].Version) { throw "The starter was built with Java $builtWith, not $($jdks[-1].Version)" }
    $jar = Get-ChildItem (Join-Path $repo 'com/portfolio/rateguard-spring-boot-starter') -Recurse -Filter '*.jar' | Select-Object -First 1
    $hash = (Get-FileHash $jar.FullName).Hash
    Write-Host "Testing $($jar.Name), built with Java $builtWith, SHA-256 $hash"

    $runs = foreach ($jdk in $jdks) { foreach ($boot in $BootVersions) { foreach ($redis in $false, $true) {
        [pscustomobject]@{ Boot = $boot; Jdk = $jdk; Redis = $redis; Folder = ''; Process = $null }
    } } }
    $number = 0
    foreach ($run in $runs) {
        while (@($runs | Where-Object { $_.Process -and -not $_.Process.HasExited }).Count -ge $Parallel) { Start-Sleep -Milliseconds 300 }
        $number++
        $run.Folder = Join-Path $work "orders-$number"   # a copy outside the repository
        New-Item -ItemType Directory $run.Folder | Out-Null
        Copy-Item (Join-Path $root 'samples/starter-consumer/pom.xml') $run.Folder
        Copy-Item (Join-Path $root 'samples/starter-consumer/src') $run.Folder -Recurse
        $env:JAVA_HOME = $run.Jdk.Home
        $arguments = @('test', "-Dspring-boot.version=$($run.Boot)")
        if ($run.Redis) { $arguments += '-Predis' }
        $run.Process = Start-Maven $run.Folder (Join-Path $run.Folder 'build.log') $arguments
    }
    $runs | ForEach-Object { $_.Process.WaitForExit() }

    $failed = $false
    $results = foreach ($run in $runs) {
        $log = Join-Path $run.Folder 'build.log'
        $reports = Read-SurefireReports (Join-Path $run.Folder 'target/surefire-reports')
        $tests = $reports.Tests; $bad = $reports.Bad; $skipped = $reports.Skipped
        $suites = $reports.Suites; $testJavas = $reports.Javas
        # The versions the application itself reports, not the ones that were asked for.
        $evidence = @(Select-String $log -Pattern '^EVIDENCE Spring Boot (\S+), Java ([0-9.]+)')
        $bootsSeen = @($evidence | ForEach-Object { $_.Matches[0].Groups[1].Value } | Select-Object -Unique)
        $appJavas = @($evidence | ForEach-Object { $_.Matches[0].Groups[2].Value } | Select-Object -Unique)
        $mavenJava = Get-MavenJava $log

        $problems = @()
        if ($run.Process.ExitCode -ne 0) { $problems += "Maven exit code $($run.Process.ExitCode)" }
        $problems += @(Get-SurefireProblems $reports $requiredSuites[$run.Redis] $run.Jdk.Version)
        if ($mavenJava -ne $run.Jdk.Version) { $problems += "Maven ran on Java $mavenJava" }
        if ($evidence.Count -eq 0) { $problems += 'the application reported no versions' }
        foreach ($boot in $bootsSeen) { if ($boot -ne $run.Boot) { $problems += "the application ran Spring Boot $boot" } }
        foreach ($java in $appJavas) { if ($java -ne $run.Jdk.Version) { $problems += "the application ran on Java $java" } }

        $ok = $problems.Count -eq 0
        if (-not $ok) {
            $failed = $true
            $firstFailure = Get-FirstFailure $log
            if ($firstFailure) { $problems += "first failure: $firstFailure" }
            Write-Host "---- failed: Spring Boot $($run.Boot), Java $($run.Jdk.Feature), Redis $($run.Redis): $($problems -join '; ')"
            Select-String $log -Pattern '^\[ERROR\]' | Select-Object -First 15 | ForEach-Object { Write-Host $_.Line }
            $name = "spring-boot-$($run.Boot)-java-$($run.Jdk.Feature)-$(if ($run.Redis) { 'redis' } else { 'no-redis' })"
            try {
                Write-Host "Kept its build log and test reports in $(Save-FailedRun $run $name)"
            } catch {
                Write-Host "Could not keep its build log and test reports: $_"
            }
        }
        [pscustomobject]@{
            'Spring Boot' = $(if ($bootsSeen) { $bootsSeen -join ',' } else { '?' })
            Intended      = "$($run.Boot) / Java $($run.Jdk.Feature)"
            'Java Maven'  = $mavenJava
            'Java tests'  = $(if ($testJavas) { $testJavas -join ',' } else { '?' })
            'Java app'    = $(if ($appJavas) { $appJavas -join ',' } else { '?' })
            Redis = $run.Redis; Suites = $suites.Count
            Executed = $tests - $skipped; Failed = $bad; Skipped = $skipped
            Result = $(if ($ok) { 'PASS' } else { 'FAIL' })
            Problems = $problems -join '; '
        }
    }
    $results | Select-Object * -ExcludeProperty Problems | Format-Table -AutoSize | Out-String -Width 200 | Write-Host

    # Every intended combination ran, once, and passed.
    $expected = $BootVersions.Count * $jdks.Count * 2
    $passed = @($results | Where-Object Result -eq 'PASS' | ForEach-Object { "$($_.Intended)|$($_.Redis)" } | Select-Object -Unique)
    $coverage = "$($passed.Count) of $expected combinations passed"

    if ($env:GITHUB_ACTIONS) {
        $utf8 = New-Object System.Text.UTF8Encoding $false
        $table = @("### Starter compatibility: $coverage", '', "Starter jar built with Java $builtWith, SHA-256 ``$hash``", '',
            '| Spring Boot (seen) | Intended | Java: Maven | Java: tests | Java: app | Redis | Executed | Failed | Skipped | Result |',
            '| --- | --- | --- | --- | --- | --- | ---: | ---: | ---: | --- |')
        $table += $results | ForEach-Object { "| $($_.'Spring Boot') | $($_.Intended) | $($_.'Java Maven') | $($_.'Java tests') | " +
            "$($_.'Java app') | $($_.Redis) | $($_.Executed) | $($_.Failed) | $($_.Skipped) | $($_.Result) $($_.Problems -replace '\|', '\|') |" }
        [IO.File]::AppendAllText($env:GITHUB_STEP_SUMMARY, ($table -join "`n") + "`n`n", $utf8)
        # Like the test totals in ci.yml: an annotation can be read without a login, the log can't.
        # A failed combination also gives its problems, among them the first failure (see Protect-Text).
        $lines = $results | ForEach-Object { ("Boot $($_.'Spring Boot'), Java $($_.'Java tests') (intended $($_.Intended)), " +
            "Redis $($_.Redis): $($_.Executed) run, $($_.Failed) failed, $($_.Skipped) skipped, $($_.Result)" +
            $(if ($_.Result -ne 'PASS') { " ($($_.Problems))" })) -replace '%', '%25' }
        $level = if ($failed -or $passed.Count -ne $expected) { 'error' } else { 'notice' }
        Write-Host "::$level title=Starter compatibility ($coverage)::$($lines -join '%0A')"
    }
    if ((Get-FileHash $jar.FullName).Hash -ne $hash) { throw 'The starter jar changed during the test' }
    if ($failed) { throw "Some combinations failed; their build logs and test reports are in $keptFailures" }
    if ($passed.Count -ne $expected -or @($results).Count -ne $expected) { throw "Only $coverage" }
    Write-Host "All $expected combinations passed with the same jar, each on its intended Spring Boot and Java version."
} finally {
    $env:JAVA_HOME = $originalJavaHome
    @($runs) | Where-Object { $_ -and $_.Process -and -not $_.Process.HasExited } | ForEach-Object { $_.Process.Kill() }
    Remove-Item $work -Recurse -Force -ErrorAction SilentlyContinue
}
