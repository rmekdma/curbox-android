<#
.SYNOPSIS
    Checks that app rules keep their own time when the device clock says something else (docs/adr/0015).
.DESCRIPTION
    A child who moves the device clock 3 hours ahead leaves it 3 hours ahead of the enforcement time, which app rules use.
    This script makes the same difference by moving the saved base of the enforcement time 3 hours back. The
    device clock itself is not touched.
    1. A rule for the enforcement time now, 3 hours before the device clock, must deny the app.
    2. A rule for the device clock time now must not deny it.
    3. After the base is put back, the rule of step 2 must deny it. Without this, a rule that never
       works would pass step 2.
    Not tried within 3 hours after the daily reset, when the two times fall on different use days.
#>

param(
    [string]$TargetPackage = "com.woodenpharm.choseonggacha",
    [string]$TargetActivity = "",
    [int]$OpenSeconds = 8
)

$ErrorActionPreference = "Stop"

. "$PSScriptRoot/lib/device-test-common.ps1"

Assert-AdbDevice
$accessibilityBackup = Backup-DeviceAccessibilitySettings
$backupFile = Join-Path $env:TEMP "curbox_clock_change_settings_backup.json"
$shiftMinutes = 180
$originalAnchor = $null
$passedAll = $true

function Restart-WithClockAnchor([string]$Anchor) {
    Set-DeviceClockAnchor -Anchor $Anchor
    $restart = Restart-TestCurboxCold -AccessibilitySettings $accessibilityBackup
    if (-not $restart.ProcessId) { throw "AppBlockerService did not bind again. Turn on Curbox accessibility first." }
    Invoke-TestDeviceShell -Command "input keyevent 3"
    Start-Sleep -Seconds 1
    $read = Get-DeviceClockAnchor
    if ($read -cne $Anchor) { throw "Curbox replaced the clock base. Expected '$Anchor', found '$read'." }
}

function Set-RuleAround([int]$Minute) {
    $snapshot = New-TimeRangeAppRuleConfig -TargetPackage $TargetPackage -AllowedMinutes 0 `
        -StartMinute (($Minute + 1440 - 10) % 1440) -EndMinute (($Minute + 20) % 1440)
    Inject-TestAppRules -AppRuleSnapshot $snapshot
}

function Test-Denied([string]$Step) {
    Invoke-TestDeviceShell -Command "am force-stop $TargetPackage"
    Start-Sleep -Seconds 1
    $sinceMs = Get-TestDeviceEpochTimeMs
    Start-TestApp -PackageName $TargetPackage -ActivityName $TargetActivity
    $flow = Wait-ForDenialFlow -TargetPackage $TargetPackage -SinceMs $sinceMs
    Invoke-TestDeviceShell -Command "input keyevent 3"
    Start-Sleep -Seconds 1
    if ($flow.Success) { Write-Success "$Step" } else { Write-Fail "$Step Focus: $($flow.Focus.RawFocus)" }
    return [bool]$flow.Success
}

function Test-StaysOpen([string]$Step) {
    Invoke-TestDeviceShell -Command "am force-stop $TargetPackage"
    Start-Sleep -Seconds 1
    $sinceMs = Get-TestDeviceEpochTimeMs
    Start-TestApp -PackageName $TargetPackage -ActivityName $TargetActivity
    Start-Sleep -Seconds $OpenSeconds
    $focus = Assert-WindowFocus -ExpectedActivity $TargetPackage -PassThru
    $flows = (Get-TestDeviceDenialFlowSummary -TargetPackage $TargetPackage -SinceMs $sinceMs).Flows
    $open = $flows -eq 0 -and (Test-TargetAppFocused -RawFocus $focus.RawFocus -PackageName $TargetPackage)
    if ($open) { Write-Success "$Step" } else { Write-Fail "$Step Denials: $flows. Focus: $($focus.RawFocus)" }
    return $open
}

try {
    Set-DeviceAwake $true
    Backup-DeviceSettings -DestinationPath $backupFile | Out-Null
    if (-not (Ensure-AccessibilityServiceBound)) { throw "AppBlockerService is not bound." }
    $anchor = Get-DeviceClockAnchor
    $shifted = Get-ShiftedClockAnchor -Anchor $anchor -ShiftMs (-$shiftMinutes * 60000)
    $originalAnchor = $anchor

    Write-Step "1. Enforcement time 3 hours behind the device clock..."
    Restart-WithClockAnchor $shifted
    $deviceMinute = (Get-DeviceTimeInfo).CurrentMinute
    Set-RuleAround (($deviceMinute + 1440 - $shiftMinutes) % 1440)
    if (-not (Test-Denied "A rule for the enforcement time denies the app.")) { $passedAll = $false }

    Write-Step "2. A rule for the device clock time..."
    Set-RuleAround $deviceMinute
    if (-not (Test-StaysOpen "A rule for the device clock time leaves the app open.")) { $passedAll = $false }

    Write-Step "3. The same rule with the original enforcement time..."
    Restart-WithClockAnchor $originalAnchor
    Set-RuleAround $deviceMinute
    if (-not (Test-Denied "The same rule denies the app when both times agree.")) { $passedAll = $false }

    if ($passedAll) {
        Write-Host "`n>>> [TOTAL TEST RESULT: PASS] App rules keep their own time. <<<`n" -ForegroundColor Green
    } else {
        Write-Host "`n>>> [TOTAL TEST RESULT: FAIL] See the failures above. <<<`n" -ForegroundColor Red
        exit 1
    }
} finally {
    Write-Step "Cleanup: restoring the enforcement time and settings..."
    try {
        if ($originalAnchor -and (Get-DeviceClockAnchor) -cne $originalAnchor) { Restart-WithClockAnchor $originalAnchor }
    } finally {
        Complete-DeviceTest -BackupPath $backupFile -TargetPackages @($TargetPackage) -AccessibilitySettings $accessibilityBackup
    }
}
