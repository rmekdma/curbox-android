<#
.SYNOPSIS
    Proves a settings change reaches the live AppBlockerService through its own DataStore collector.
.DESCRIPTION
    The change is written in the main process through the debug settings patch seam
    (Set-DeviceSettingsFields), which updates DataStore. This script never sends
    neth.iecal.curbox.refresh.app_rules or refresh.appblocker. A refresh only republishes the
    last settings the service applied and carries no value, so the new rule can reach the
    service only through its settings collector.
    The outcome is observed from the target app:
      1. No rule: the target app opens and no denial flow runs.
      2. Rule patched in: launching the target app ends in a denial flow (Home, GuardianApprovalActivity).
      3. Rule patched out: the target app opens again and no denial flow runs.
    The cleanup in finally does send refresh broadcasts, but only after every assertion.
#>

param(
    [string]$TargetPackage = "com.woodenpharm.choseonggacha",
    [string]$TargetActivity = "",
    [string]$ContributorPackage = "com.initialcoms.ridi"
)

$ErrorActionPreference = "Stop"

. "$PSScriptRoot/lib/device-test-common.ps1"

Assert-AdbDevice
$accessibilityBackup = Backup-DeviceAccessibilitySettings

$tmpDir = Join-Path $env:TEMP "curbox_test"
if (-not (Test-Path $tmpDir)) {
    New-Item -ItemType Directory -Path $tmpDir | Out-Null
}
$backupFile = Join-Path $tmpDir "settings_collector_backup.json"

# Waits out the 300ms denial timer plus slack, then reports what the target launch ended in.
function Test-TargetLaunchOutcome([string]$Package, [long]$SinceMs, [int]$SettleSeconds = 4) {
    Start-Sleep -Seconds $SettleSeconds
    $summary = Get-TestDeviceDenialFlowSummary -TargetPackage $Package -SinceMs $SinceMs
    $focus = Assert-WindowFocus -ExpectedActivity ([regex]::Escape($Package)) -PassThru
    return [pscustomobject]@{
        Summary = $summary
        TargetInFront = $focus.Success
        RawFocus = $focus.RawFocus
        Allowed = ($summary.GuardianStartCount -eq 0) -and $focus.Success
    }
}

function Send-TargetHome {
    Invoke-TestDeviceShell -Command "input keyevent 3"
    # A launch right after Home races the 300ms denial timer of the previous flow.
    Start-Sleep -Seconds 1
}

$failures = New-Object System.Collections.Generic.List[string]

try {
    Write-Step "1. Backing up device settings.json..."
    Backup-DeviceSettings -DestinationPath $backupFile | Out-Null
    Write-Success "Backup saved to $backupFile"

    if (-not (Test-AccessibilityServiceBound)) {
        throw "AppBlockerService is not bound; the collector under test is not running."
    }

    $ruleSnapshot = New-ContributorAppRuleConfig -TargetPackage $TargetPackage `
        -ContributorPackage $ContributorPackage -RequiredMinutes 1440 `
        -TargetGroupId "collector-target-group" -ContributorGroupId "collector-contrib-group" `
        -RuleId "collector-rule-01"
    $emptySnapshot = [PSCustomObject]@{ appGroups = @(); appRules = @() }

    Set-DeviceAwake $true
    Invoke-TestDeviceShell -Command "wm dismiss-keyguard"

    Write-Step "2. Patching in an empty rule set through the seam (no refresh broadcast)..."
    # The generation reset keeps usage recorded earlier today out of the rule evaluation.
    Set-DeviceSettingsFields -Fields @{
        appRuleSnapshot = $emptySnapshot
        useDayGenerationStartedAtMs = [System.DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    }
    Start-Sleep -Seconds 2

    Write-Step "3. Target app must open with no rule..."
    Invoke-TestDeviceShell -Command "am force-stop $TargetPackage"
    Start-Sleep -Seconds 1
    $sinceMs = Get-TestDeviceEpochTimeMs
    Start-TestApp -PackageName $TargetPackage -ActivityName $TargetActivity
    $baseline = Test-TargetLaunchOutcome -Package $TargetPackage -SinceMs $sinceMs
    Write-Host "Focus: $($baseline.RawFocus) (guardianStarts=$($baseline.Summary.GuardianStartCount))"
    if ($baseline.Allowed) {
        Write-Success "No rule: the target app opened and no denial flow ran."
    } else {
        Write-Fail "No rule: expected the target app in front with no guardian screen."
        $failures.Add("baseline: target was not allowed with an empty rule set ($($baseline.RawFocus))")
    }

    Write-Step "4. Patching in a blocking rule through the seam (no refresh broadcast)..."
    Send-TargetHome
    Set-DeviceSettingsFields -Fields @{ appRuleSnapshot = $ruleSnapshot }
    Start-Sleep -Seconds 2

    Write-Step "5. Target launch must now be denied by the live service..."
    $sinceMs = Get-TestDeviceEpochTimeMs
    Start-TestApp -PackageName $TargetPackage -ActivityName $TargetActivity
    $denial = Wait-ForDenialFlow -TargetPackage $TargetPackage -SinceMs $sinceMs
    Write-Host "Focus: $($denial.Focus.RawFocus) (flows=$($denial.Summary.Flows), violations=$($denial.Summary.Violations))"
    if ($denial.Success) {
        Write-Success "Blocking rule applied: denial flow ran and GuardianApprovalActivity is on top."
    } else {
        Write-Fail "Blocking rule was not applied by the service after a seam write."
        $failures.Add("collector apply: target launch was not denied after the rule was patched in without refresh ($($denial.Focus.RawFocus))")
    }

    Write-Step "6. Patching the rule out through the seam (no refresh broadcast)..."
    Send-TargetHome
    Set-DeviceSettingsFields -Fields @{ appRuleSnapshot = $emptySnapshot }
    Start-Sleep -Seconds 2

    Write-Step "7. Target app must open again..."
    $sinceMs = Get-TestDeviceEpochTimeMs
    Start-TestApp -PackageName $TargetPackage -ActivityName $TargetActivity
    $released = Test-TargetLaunchOutcome -Package $TargetPackage -SinceMs $sinceMs
    Write-Host "Focus: $($released.RawFocus) (guardianStarts=$($released.Summary.GuardianStartCount))"
    if ($released.Allowed) {
        Write-Success "Rule removed: the target app opened and no denial flow ran."
    } else {
        Write-Fail "Rule removal was not applied by the service after a seam write."
        $failures.Add("collector release: target stayed denied after the rule was patched out without refresh ($($released.RawFocus))")
    }

    if ($failures.Count -eq 0) {
        Write-Host "`n>>> [TOTAL TEST RESULT: PASS] Service applied rule changes through its settings collector without a refresh broadcast. <<<`n" -ForegroundColor Green
    } else {
        $failures | ForEach-Object { Write-Host "[FAILED ASSERTION] $_" -ForegroundColor Red }
        Write-Host "`n>>> [TOTAL TEST RESULT: FAIL] Verification failed! <<<`n" -ForegroundColor Red
        exit 1
    }
} finally {
    Write-Step "8. Cleanup & Restoring original settings.json..."
    Complete-DeviceTest -BackupPath $backupFile -TargetPackages @($TargetPackage) -AccessibilitySettings $accessibilityBackup
}
