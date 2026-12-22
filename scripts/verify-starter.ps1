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
$root = Split-Path $PSScriptRoot
$work = Join-Path ([IO.Path]::GetTempPath()) ("rateguard-starter-" + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$repo = Join-Path $work 'm2'
$mvn = (Get-Command mvn -CommandType Application | Select-Object -First 1).Source
$userRepo = Join-Path $HOME '.m2/repository'
# New files go to $repo; what is already downloaded is read from the usual repository.
$maven = @('-B', '-ntp', "`"-Dmaven.repo.local=$repo`"", "`"-Dmaven.repo.local.tail=$userRepo`"")
$originalJavaHome = $env:JAVA_HOME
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
        $tests = $bad = $skipped = 0
        $suites = @{}
        $testJavas = @()
        $withoutJava = @()
        Get-ChildItem (Join-Path $run.Folder 'target/surefire-reports/TEST-*.xml') -ErrorAction SilentlyContinue | ForEach-Object {
            $suite = ([xml](Get-Content $_.FullName -Raw -Encoding UTF8)).testsuite
            $tests += [int]$suite.tests; $skipped += [int]$suite.skipped
            $bad += [int]$suite.failures + [int]$suite.errors
            $suites[$suite.GetAttribute('name')] = [int]$suite.tests - [int]$suite.skipped
            # The Java the test JVM ran on, as Surefire recorded it. A report without it fails the run.
            $java = $suite.SelectSingleNode("properties/property[@name='java.version']")
            if ($java) { $testJavas += $java.GetAttribute('value') } else { $withoutJava += $suite.GetAttribute('name') }
        }
        $testJavas = @($testJavas | Select-Object -Unique)
        # The versions the application itself reports, not the ones that were asked for.
        $evidence = @(Select-String $log -Pattern '^EVIDENCE Spring Boot (\S+), Java ([0-9.]+)')
        $bootsSeen = @($evidence | ForEach-Object { $_.Matches[0].Groups[1].Value } | Select-Object -Unique)
        $appJavas = @($evidence | ForEach-Object { $_.Matches[0].Groups[2].Value } | Select-Object -Unique)
        $mavenJava = Get-MavenJava $log

        $problems = @()
        if ($run.Process.ExitCode -ne 0) { $problems += "Maven exit code $($run.Process.ExitCode)" }
        if ($tests -eq 0) { $problems += 'no tests ran' }
        if ($bad -gt 0) { $problems += "$bad failed or had errors" }
        if ($skipped -gt 0) { $problems += "$skipped skipped" }
        foreach ($name in $requiredSuites[$run.Redis]) {
            if (-not $suites.ContainsKey($name) -or $suites[$name] -le 0) { $problems += "$name did not run" }
        }
        if ($mavenJava -ne $run.Jdk.Version) { $problems += "Maven ran on Java $mavenJava" }
        if ($testJavas.Count -eq 0) { $problems += 'no test JVM reported its Java version' }
        foreach ($name in $withoutJava) { $problems += "$name doesn't name the Java it ran on" }
        foreach ($java in $testJavas) { if ($java -ne $run.Jdk.Version) { $problems += "tests ran on Java $java" } }
        if ($evidence.Count -eq 0) { $problems += 'the application reported no versions' }
        foreach ($boot in $bootsSeen) { if ($boot -ne $run.Boot) { $problems += "the application ran Spring Boot $boot" } }
        foreach ($java in $appJavas) { if ($java -ne $run.Jdk.Version) { $problems += "the application ran on Java $java" } }

        $ok = $problems.Count -eq 0
        if (-not $ok) {
            $failed = $true
            Write-Host "---- failed: Spring Boot $($run.Boot), Java $($run.Jdk.Feature), Redis $($run.Redis): $($problems -join '; ')"
            Select-String $log -Pattern '^\[ERROR\]' | Select-Object -First 15 | ForEach-Object { Write-Host $_.Line }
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
            "$($_.'Java app') | $($_.Redis) | $($_.Executed) | $($_.Failed) | $($_.Skipped) | $($_.Result) $($_.Problems) |" }
        [IO.File]::AppendAllText($env:GITHUB_STEP_SUMMARY, ($table -join "`n") + "`n`n", $utf8)
        # Like the test totals in ci.yml: an annotation can be read without a login, the log can't.
        $lines = $results | ForEach-Object { "Boot $($_.'Spring Boot'), Java $($_.'Java tests') (intended $($_.Intended)), " +
            "Redis $($_.Redis): $($_.Executed) run, $($_.Failed) failed, $($_.Skipped) skipped, $($_.Result)" }
        $level = if ($failed -or $passed.Count -ne $expected) { 'error' } else { 'notice' }
        Write-Host "::$level title=Starter compatibility ($coverage)::$($lines -join '%0A')"
    }
    if ((Get-FileHash $jar.FullName).Hash -ne $hash) { throw 'The starter jar changed during the test' }
    if ($failed) { throw 'Some combinations failed' }
    if ($passed.Count -ne $expected -or @($results).Count -ne $expected) { throw "Only $coverage" }
    Write-Host "All $expected combinations passed with the same jar, each on its intended Spring Boot and Java version."
} finally {
    $env:JAVA_HOME = $originalJavaHome
    @($runs) | Where-Object { $_ -and $_.Process -and -not $_.Process.HasExited } | ForEach-Object { $_.Process.Kill() }
    Remove-Item $work -Recurse -Force -ErrorAction SilentlyContinue
}
