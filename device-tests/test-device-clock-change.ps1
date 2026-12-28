<#
.SYNOPSIS
    Checks that app rules, focus mode and the uninstall protection wait keep their own time when the
    device clock says something else (docs/adr/0015).
.DESCRIPTION
    A child who moves the device clock 3 hours ahead leaves it 3 hours ahead of the enforcement time, which app rules use.
    This script makes the same difference by moving the saved base of the enforcement time 3 hours back. The
    device clock itself is not touched.
    1. A rule for the enforcement time now, 3 hours before the device clock, must deny the app.
    2. A rule for the device clock time now must not deny it.
    3. A locked focus session and an uninstall protection wait that are over by the device clock, but
       not by the enforcement time, must both go on.
    4. After the base is put back, both must be over. Without this, a wait that never ends would pass
       step 3.
    5. The rule of step 2 must now deny the app. Without this, a rule that never works would pass step 2.
    Refuses to run while Curbox is a device admin or its uninstall protection is on, because step 4 ends its uninstall protection.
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

function Set-WaitsOverByDeviceClock {
    $nowMs = Get-TestDeviceEpochTimeMs
    if (-not $nowMs) { throw "Could not read the device clock." }
    $fields = New-FocusModeSettingsFields -SelectedPackage $TargetPackage -BlockMode "BLOCK_SELECTED" -EndTimeMs ($nowMs - 3600000)
    $fields.manualFocusGroups[0].exitable = $false
    # A cooldown takes 24 hours: over for an hour by the device clock, 2 hours left by the enforcement time.
    $fields.antiUninstallConfig2 = @{
        isEnabled = $true; mode = "COOLDOWN"; passwordHash = ""; timedUnlockDays = 7
        unlockRequestedAtMs = $nowMs - 25 * 3600000; blockSettingsApp = $false
    }
    Set-DeviceSettingsFields -Fields $fields
    Start-Sleep -Seconds 3
}

function Test-FocusSendsHome([string]$Step) {
    Invoke-TestDeviceShell -Command "am force-stop $TargetPackage"
    Start-Sleep -Seconds 1
    Start-TestApp -PackageName $TargetPackage -ActivityName $TargetActivity
    Start-Sleep -Seconds 5
    $focus = Assert-WindowFocus -ExpectedActivity $TargetPackage -PassThru
    $sentHome = -not (Test-TargetAppFocused -RawFocus $focus.RawFocus -PackageName $TargetPackage)
    if ($sentHome) { Write-Success "$Step" } else { Write-Fail "$Step Focus: $($focus.RawFocus)" }
    return $sentHome
}

function Test-ProtectionIs([bool]$Expected, [string]$Step) {
    $actual = [bool](Get-DeviceSettings -AsObject).antiUninstallConfig2.isEnabled
    if ($actual -eq $Expected) { Write-Success "$Step" } else { Write-Fail "$Step Stored: $actual" }
    return $actual -eq $Expected
}

try {
    if ((Get-TestDeviceShellOutput -Command "dumpsys device_policy") -match 'neth\.iecal\.curbox\.debug/') {
        throw "Curbox is a device admin here. Turn off its uninstall protection first."
    }
    if ((Get-DeviceSettings -AsObject).antiUninstallConfig2.isEnabled) {
        throw "Uninstall protection is on. Turn it off first, because step 4 ends it."
    }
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

    Write-Step "3. A locked focus session and an uninstall wait that are over only by the device clock..."
    Set-WaitsOverByDeviceClock
    if (-not (Test-FocusSendsHome "The locked focus session still sends the app Home.")) { $passedAll = $false }
    if (-not (Test-ProtectionIs $true "Uninstall protection stays on.")) { $passedAll = $false }

    Write-Step "4. The same waits with the original enforcement time..."
    Restart-WithClockAnchor $originalAnchor
    Set-RuleAround (($deviceMinute + 720) % 1440)
    if (-not (Test-StaysOpen "The focus session is over.")) { $passedAll = $false }
    if (-not (Test-ProtectionIs $false "The uninstall wait is over and protection is off.")) { $passedAll = $false }

    Write-Step "5. The rule of step 2 with the original enforcement time..."
    Set-RuleAround $deviceMinute
    if (-not (Test-Denied "The same rule denies the app when both times agree.")) { $passedAll = $false }

    if ($passedAll) {
        Write-Host "`n>>> [TOTAL TEST RESULT: PASS] App rules, focus mode and the uninstall wait keep their own time. <<<`n" -ForegroundColor Green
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
