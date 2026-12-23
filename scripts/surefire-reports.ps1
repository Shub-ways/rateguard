# How scripts/verify-starter.ps1 reads the Surefire reports of one Maven run, kept apart so that
# scripts/tests/test-surefire-reports.ps1 can check it on synthetic reports. Dot-source it.
# Works in Windows PowerShell 5.1 and PowerShell 7.

# Totals, the executed tests of each suite, and the Java version each test JVM reported.
function Read-SurefireReports([string]$folder) {
    $reports = [pscustomobject]@{ Tests = 0; Bad = 0; Skipped = 0; Suites = @{}; Javas = @(); WithoutJava = @() }
    Get-ChildItem (Join-Path $folder 'TEST-*.xml') -ErrorAction SilentlyContinue | ForEach-Object {
        # A report that isn't XML stops the check: [xml] throws.
        $suite = ([xml](Get-Content $_.FullName -Raw -Encoding UTF8)).testsuite
        $reports.Tests += [int]$suite.tests; $reports.Skipped += [int]$suite.skipped
        $reports.Bad += [int]$suite.failures + [int]$suite.errors
        $reports.Suites[$suite.GetAttribute('name')] = [int]$suite.tests - [int]$suite.skipped
        # The Java the test JVM ran on, as Surefire recorded it. A report without it fails the run.
        $java = $suite.SelectSingleNode("properties/property[@name='java.version']")
        if ($java) { $reports.Javas += $java.GetAttribute('value') } else { $reports.WithoutJava += $suite.GetAttribute('name') }
    }
    $reports.Javas = @($reports.Javas | Select-Object -Unique)
    $reports
}

# What is wrong with a run's reports: no tests, failed or skipped tests, a required suite that
# didn't run, a test JVM that doesn't name its Java or ran on another one. Empty if nothing is.
function Get-SurefireProblems($reports, [string[]]$requiredSuites, [string]$javaVersion) {
    $problems = @()
    if ($reports.Tests -eq 0) { $problems += 'no tests ran' }
    if ($reports.Bad -gt 0) { $problems += "$($reports.Bad) failed or had errors" }
    if ($reports.Skipped -gt 0) { $problems += "$($reports.Skipped) skipped" }
    foreach ($name in $requiredSuites) {
        if (-not $reports.Suites.ContainsKey($name) -or $reports.Suites[$name] -le 0) { $problems += "$name did not run" }
    }
    if ($reports.Javas.Count -eq 0) { $problems += 'no test JVM reported its Java version' }
    foreach ($name in $reports.WithoutJava) { $problems += "$name doesn't name the Java it ran on" }
    foreach ($java in $reports.Javas) { if ($java -ne $javaVersion) { $problems += "tests ran on Java $java" } }
    $problems
}
