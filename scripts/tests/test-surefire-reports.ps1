<#
.SYNOPSIS
  Tests scripts/surefire-reports.ps1, which scripts/verify-starter.ps1 uses to judge each run,
  on synthetic Surefire reports. Exits 1 if any case gives other problems than expected.

.DESCRIPTION
  Needs nothing but PowerShell: Windows PowerShell 5.1 or PowerShell 7, on Windows or Linux.
  Run it with: ./scripts/tests/test-surefire-reports.ps1
#>
$ErrorActionPreference = 'Stop'
. (Join-Path (Split-Path $PSScriptRoot) 'surefire-reports.ps1')

$base = Join-Path ([IO.Path]::GetTempPath()) ("surefire-reports-test-" + [Guid]::NewGuid().ToString('N').Substring(0, 8))
$required = @('com.example.OrdersTest', 'com.example.PoliciesTest')
$java = '21.0.13.1'
$script:failures = 0
$script:count = 0

# One report shaped like Surefire's: java.version sits among other properties, some of whose
# names contain it. -JavaVersion $null leaves java.version out; -NoProperties leaves out the
# whole properties element, as Surefire does with enablePropertiesElement=false.
function New-Report([string]$folder, [string]$name, [int]$tests = 3, [int]$failures = 0, [int]$errors = 0,
                    [int]$skipped = 0, [AllowNull()][string]$JavaVersion = $java, [switch]$NoProperties) {
    New-Item -ItemType Directory -Force $folder | Out-Null
    $properties = ''
    if (-not $NoProperties) {
        $javaLine = if ($JavaVersion) { "`n    <property name=`"java.version`" value=`"$JavaVersion`"/>" } else { '' }
        $properties = "`n  <properties>`n    <property name=`"java.specification.version`" value=`"21`"/>" +
            "`n    <property name=`"java.vm.version`" value=`"21.0.13.1+2-LTS`"/>$javaLine`n  </properties>"
    }
    $xml = "<?xml version=`"1.0`" encoding=`"UTF-8`"?>`n<testsuite xmlns:xsi=`"http://www.w3.org/2001/XMLSchema-instance`" " +
        "version=`"3.0.2`" name=`"$name`" time=`"1.0`" tests=`"$tests`" errors=`"$errors`" skipped=`"$skipped`" " +
        "failures=`"$failures`" flakes=`"0`">$properties`n  <testcase name=`"works`" classname=`"$name`" time=`"0.1`"/>`n</testsuite>`n"
    [IO.File]::WriteAllText((Join-Path $folder "TEST-$name.xml"), $xml, (New-Object System.Text.UTF8Encoding $false))
}

# Reads the folder's reports and compares the problems with the expected ones, in order.
function Test-Case([string]$name, [string]$folder, [string[]]$expected) {
    $script:count++
    $expected = @($expected | Where-Object { $_ })
    try { $actual = @(Get-SurefireProblems (Read-SurefireReports $folder) $required $java) }
    catch { $actual = @("CRASHED: $($_.Exception.Message)") }
    if (($actual -join "`n") -ceq ($expected -join "`n")) {
        Write-Host "PASS  $name"
    } else {
        $script:failures++
        Write-Host "FAIL  $name"
        Write-Host "      expected: $(if ($expected) { $expected -join ' | ' } else { '(no problems)' })"
        Write-Host "      actual:   $(if ($actual) { $actual -join ' | ' } else { '(no problems)' })"
    }
}

function New-Case([string]$name) { Join-Path $base $name }

try {
    $f = New-Case 'valid'
    New-Report $f 'com.example.OrdersTest'; New-Report $f 'com.example.PoliciesTest'
    Test-Case 'valid reports on the intended Java pass' $f @()

    $f = New-Case 'no-properties'
    New-Report $f 'com.example.OrdersTest' -NoProperties; New-Report $f 'com.example.PoliciesTest' -NoProperties
    Test-Case 'reports without a properties element fail, naming each suite' $f @(
        'no test JVM reported its Java version',
        "com.example.OrdersTest doesn't name the Java it ran on",
        "com.example.PoliciesTest doesn't name the Java it ran on")

    $f = New-Case 'one-without-properties'
    New-Report $f 'com.example.OrdersTest'; New-Report $f 'com.example.PoliciesTest' -NoProperties
    Test-Case 'one report without properties fails the run' $f @("com.example.PoliciesTest doesn't name the Java it ran on")

    $f = New-Case 'no-java-version'
    New-Report $f 'com.example.OrdersTest' -JavaVersion $null; New-Report $f 'com.example.PoliciesTest'
    Test-Case 'java.specification.version and java.vm.version do not stand in for java.version' $f @(
        "com.example.OrdersTest doesn't name the Java it ran on")

    $f = New-Case 'wrong-java'
    New-Report $f 'com.example.OrdersTest' -JavaVersion '25.0.5.1'; New-Report $f 'com.example.PoliciesTest'
    Test-Case 'a test JVM on another Java fails the run' $f @('tests ran on Java 25.0.5.1')

    $f = New-Case 'failure'
    New-Report $f 'com.example.OrdersTest' -failures 1; New-Report $f 'com.example.PoliciesTest'
    Test-Case 'a failed test fails the run' $f @('1 failed or had errors')

    $f = New-Case 'error'
    New-Report $f 'com.example.OrdersTest'; New-Report $f 'com.example.PoliciesTest' -errors 2
    Test-Case 'a test error fails the run' $f @('2 failed or had errors')

    $f = New-Case 'skipped'
    New-Report $f 'com.example.OrdersTest' -skipped 1; New-Report $f 'com.example.PoliciesTest'
    Test-Case 'a skipped test fails the run' $f @('1 skipped')

    $f = New-Case 'all-skipped'
    New-Report $f 'com.example.OrdersTest'; New-Report $f 'com.example.PoliciesTest' -skipped 3
    Test-Case 'a required suite whose tests were all skipped did not run' $f @('3 skipped', 'com.example.PoliciesTest did not run')

    $f = New-Case 'suite-missing'
    New-Report $f 'com.example.OrdersTest'; New-Report $f 'com.example.OtherTest'
    Test-Case 'a missing required suite fails the run' $f @('com.example.PoliciesTest did not run')

    $f = New-Case 'zero-tests'
    New-Report $f 'com.example.OrdersTest' -tests 0; New-Report $f 'com.example.PoliciesTest' -tests 0
    Test-Case 'reports with no tests fail the run' $f @(
        'no tests ran', 'com.example.OrdersTest did not run', 'com.example.PoliciesTest did not run')

    $f = New-Case 'empty-folder'
    New-Item -ItemType Directory -Force $f | Out-Null
    Test-Case 'a folder without reports fails the run' $f @(
        'no tests ran', 'com.example.OrdersTest did not run', 'com.example.PoliciesTest did not run',
        'no test JVM reported its Java version')

    Test-Case 'a missing reports folder fails the run' (New-Case 'does-not-exist') @(
        'no tests ran', 'com.example.OrdersTest did not run', 'com.example.PoliciesTest did not run',
        'no test JVM reported its Java version')

    $script:count++
    $f = New-Case 'not-xml'
    New-Report $f 'com.example.OrdersTest'
    [IO.File]::WriteAllText((Join-Path $f 'TEST-com.example.PoliciesTest.xml'), '<testsuite name="cut off')
    try { $null = Read-SurefireReports $f; $script:failures++; Write-Host 'FAIL  a report that is not XML stops the check: no error' }
    catch { Write-Host 'PASS  a report that is not XML stops the check' }
} finally {
    Remove-Item $base -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Host "$($script:count - $script:failures) of $($script:count) cases passed"
if ($script:failures) { exit 1 }
