<#
.SYNOPSIS
    End-to-end test script for Contributor App Usage Unlock Flow on a connected device via ADB.
.DESCRIPTION
    1. Backs up original settings.json from device using device-test-common.
    2. Injects test AppRule configuration requiring 1 minute of contributor app usage.
    3. Launches target app and verifies GuardianApprovalActivity blocks it with '사용 조건 미달' (Step 1).
    4. Taps the contributor app icon on the guardian screen and keeps that app in front for 70s to accumulate usage (Step 2).
    5. Returns to home screen and waits 2s to flush usage session (Step 3).
    6. Relaunches target app and verifies it is unblocked and running in foreground (Step 4).
    7. Restores original settings.json and cleans up (Step 5).
#>

param(
    [string]$TargetPackage = "com.woodenpharm.choseonggacha",
    [string]$TargetActivity = "",
    [string]$ContributorPackage = "com.initialcoms.ridi",
    [int]$UsageWaitSeconds = 70
)

$ErrorActionPreference = "Stop"

. "$PSScriptRoot/lib/device-test-common.ps1"

Assert-AdbDevice
$accessibilityBackup = Backup-DeviceAccessibilitySettings

$tmpDir = Join-Path $env:TEMP "curbox_contrib_test"
if (-not (Test-Path $tmpDir)) {
    New-Item -ItemType Directory -Path $tmpDir | Out-Null
}

$backupFile = Join-Path $tmpDir "settings_backup.json"
$passedAll = $true

try {
    Write-Step "0. Backing up device settings.json..."
    $rawSettings = Backup-DeviceSettings -DestinationPath $backupFile
    Write-Success "Backup saved to $backupFile"

    $testEpochMs = [long](adb shell "date +%s%3N").Trim()
    $appRuleSnapshot = New-ContributorAppRuleConfig `
        -TargetPackage $TargetPackage `
        -ContributorPackage $ContributorPackage `
        -RequiredMinutes 1 `
        -AllowedMinutes 1440 `
        -EffectiveFromMs $testEpochMs

    Inject-TestAppRules -AppRuleSnapshot $appRuleSnapshot
    Write-Success "Test AppRule configuration injected successfully."

    Write-Step "1-1. Ensuring device is awake..."
    Set-DeviceAwake $true
    adb shell "input keyevent 224"
    adb shell "wm dismiss-keyguard"
    Start-Sleep -Seconds 1

    Write-Step "1-2. Launching Target App ($TargetPackage) - Expecting Block (GuardianApprovalActivity)..."
    adb shell "am force-stop $TargetPackage" | Out-Null
    # Stopped before the guardian screen opens, so only its icon can bring the app to the front.
    adb shell "am force-stop $ContributorPackage" | Out-Null
    Start-Sleep -Seconds 1
    $denialSinceMs = Get-TestDeviceEpochTimeMs
    Start-TestApp -PackageName $TargetPackage -ActivityName $TargetActivity

    # The denied app goes Home first; the guardian screen opens about 300ms later.
    $denialFlow = Wait-ForDenialFlow -TargetPackage $TargetPackage -SinceMs $denialSinceMs -TimeoutSeconds 8
    $focusResult = @{ Success = $denialFlow.Success; RawFocus = "$($denialFlow.Focus.RawFocus) (flows=$($denialFlow.Summary.Flows), violations=$($denialFlow.Summary.Violations))" }
    Write-Host "Focused Window/App: $($focusResult.RawFocus)"

    if ($focusResult.Success) {
        Write-Success "GuardianApprovalActivity is on top of screen!"
    } else {
        Write-Fail "GuardianApprovalActivity is NOT on top."
        $passedAll = $false
    }

    $uiDump = Dump-UI
    $hasConditionNotMet = $uiDump -match "사용 조건 미달" -or $uiDump -match "Usage condition not met"
    if ($hasConditionNotMet) {
        Write-Success "Lock Screen correctly displays '사용 조건 미달 (Usage condition not met)'!"
    } else {
        Write-Fail "Lock Screen does not display '사용 조건 미달'."
        $passedAll = $false
    }

    if ($uiDump -match "• [0-9]+m/[0-9]+m" -or $uiDump -match "부족" -or $uiDump -match "needed") {
        Write-Success "Lock Screen displays progress / shortfall details!"
    } else {
        Write-Fail "Lock Screen does not display progress / shortfall details."
        $passedAll = $false
    }

    Write-Step "2. Opening Contributor App ($ContributorPackage) from its guardian screen icon and holding foreground for ${UsageWaitSeconds}s..."
    # The icons load after the screen opens. Never start the app another way: the icon is under test.
    $iconWatch = [System.Diagnostics.Stopwatch]::StartNew()
    do {
        $icons = @(Get-ContributorAppIcons -Xml (Dump-UI))
        if ($icons.Count -eq 0) { Start-Sleep -Milliseconds 500 }
    } while ($icons.Count -eq 0 -and $iconWatch.Elapsed.TotalSeconds -lt 10)
    if ($icons.Count -ne 1) {
        throw "Expected one contributor app icon on the guardian screen, found $($icons.Count)."
    }
    Write-Success "Guardian screen shows the contributor app icon '$($icons[0].Label)'."
    Invoke-TestDeviceShell -Command "input tap $($icons[0].X) $($icons[0].Y)"

    $contribFocus = Wait-ForWindowFocus -ExpectedActivity ([regex]::Escape("$ContributorPackage/")) -TimeoutSeconds 10
    Write-Host "Contributor Focused Window/App: $($contribFocus.RawFocus)"
    if (-not $contribFocus.Success) {
        throw "Tapping the icon did not bring $ContributorPackage to the front."
    }
    Write-Success "The icon opened the contributor app."

    $closeWatch = [System.Diagnostics.Stopwatch]::StartNew()
    do {
        $guardian = Get-ActivityTaskStateFromDump `
            -Dump (Get-TestDeviceShellOutput -Command "dumpsys activity activities") `
            -PackageName "neth.iecal.curbox.debug" `
            -ActivityName "neth.iecal.curbox.ui.activity.GuardianApprovalActivity"
        if ($guardian) { Start-Sleep -Milliseconds 250 }
    } while ($guardian -and $closeWatch.Elapsed.TotalSeconds -lt 10)
    if ($guardian) {
        Write-Fail "The guardian screen is still open (state=$($guardian.State))."
        $passedAll = $false
    } else {
        Write-Success "The guardian screen closed by itself."
    }

    Write-Host "Accumulating usage for $UsageWaitSeconds seconds (monitoring 20s heartbeats)..." -ForegroundColor Cyan
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($sw.Elapsed.TotalSeconds -lt $UsageWaitSeconds) {
        $remaining = [math]::Max(0, [int]($UsageWaitSeconds - $sw.Elapsed.TotalSeconds))
        Write-Host "Elapsed: $([int]$sw.Elapsed.TotalSeconds)s / ${UsageWaitSeconds}s (remaining: ${remaining}s)"
        Start-Sleep -Seconds 10
    }
    Write-Success "Usage accumulation completed ($([int]$sw.Elapsed.TotalSeconds) seconds)."

    Write-Step "3. Navigating to Home and waiting 2 seconds to flush usage session..."
    adb shell "input keyevent 3"
    Start-Sleep -Seconds 2
    Write-Success "Switched to Home screen and waited 2 seconds for session flush."

    Write-Step "4. Relaunching Target App ($TargetPackage) - Expecting Unblocked (target app on top)..."
    adb shell "am force-stop $TargetPackage" | Out-Null
    Start-Sleep -Seconds 1
    Start-TestApp -PackageName $TargetPackage -ActivityName $TargetActivity
    Start-Sleep -Seconds 3

    $finalFocus = Assert-WindowFocus -ExpectedActivity "$TargetPackage" -PassThru
    Write-Host "Target App Focused Window/App: $($finalFocus.RawFocus)"

    # Require the app itself: Home or the guardian screen in front is a failure.
    if (-not (Test-TargetAppFocused -RawFocus $finalFocus.RawFocus -PackageName $TargetPackage)) {
        # Retry once after 1 second if still transitioning
        Start-Sleep -Seconds 1
        $finalFocus = Assert-WindowFocus -ExpectedActivity "$TargetPackage" -PassThru
    }
    if (Test-TargetAppFocused -RawFocus $finalFocus.RawFocus -PackageName $TargetPackage) {
        Write-Success "Target App ($TargetPackage) is unblocked and in front!"
    } else {
        Write-Fail "Target App was NOT unblocked or is not in front! Current focus: $($finalFocus.RawFocus)"
        $passedAll = $false
    }

    Write-Step "5. Final Result Summary"
    if ($passedAll) {
        Write-Host "
=================================================================================" -ForegroundColor Green
        Write-Host ">>> [TOTAL CONTRIBUTOR FLOW RESULT: PASS] Contributor Unlock verified! <<<" -ForegroundColor Green
        Write-Host "=================================================================================
" -ForegroundColor Green
    } else {
        Write-Host "
=================================================================================" -ForegroundColor Red
        Write-Host ">>> [TOTAL CONTRIBUTOR FLOW RESULT: FAIL] Some checks failed. Inspect logs above. <<<" -ForegroundColor Red
        Write-Host "=================================================================================
" -ForegroundColor Red
        exit 1
    }

} finally {
    Write-Step "Cleanup: Restoring original settings and returning home..."
    Complete-DeviceTest -BackupPath $backupFile -TargetPackages @($TargetPackage, $ContributorPackage) -AccessibilitySettings $accessibilityBackup
}
