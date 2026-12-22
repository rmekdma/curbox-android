<#
.SYNOPSIS
    E2E test for repeated app rule denials (overlay tickets 08 and 13) on a connected device via ADB.
.DESCRIPTION
    1. Records accessibility settings and settings.json, then installs an always-denying rule.
    2. Launches the denied app three times (cold start, warm start, launcher start again).
    3. Each launch must go Home and open GuardianApprovalActivity exactly once, and the
       denied app must not come back to the front while the guardian screen is open.
    4. Leaving the guardian screen with BACK must not open it again without a new launch.
    5. Restores settings.json and accessibility settings.
    Judged from ActivityTaskManager START lines (target, Home, guardian) and window focus.
#>

param(
    [string]$TargetPackage = "com.woodenpharm.choseonggacha",
    [string]$TargetActivity = "",
    [string]$DeviceId = "",
    [int]$LaunchCount = 3,
    [int]$HoldSeconds = 6,
    [int]$IdleSecondsAfterBack = 6,
    [int]$MaxHomeToGuardianGapMs = 3000
)

$ErrorActionPreference = "Stop"

# Dot-source common device testing harness
. "$PSScriptRoot/lib/device-test-common.ps1"

# Every harness helper calls plain adb, so the device is chosen through ANDROID_SERIAL.
$previousAndroidSerial = $env:ANDROID_SERIAL
if (-not [string]::IsNullOrWhiteSpace($DeviceId)) { $env:ANDROID_SERIAL = $DeviceId }

Assert-AdbDevice
$accessibilityBackup = Backup-DeviceAccessibilitySettings

$tmpDir = Join-Path $env:TEMP "curbox_overlay_repeat_denial_test"
if (-not (Test-Path $tmpDir)) {
    New-Item -ItemType Directory -Path $tmpDir | Out-Null
}
$backupFile = Join-Path $tmpDir "settings_backup.json"
$passedAll = $true

# Matches only the focused window of the denied app, not mFocusedApp lines.
$targetFocusPattern = "mCurrentFocus=Window\{[^}]* $([regex]::Escape($TargetPackage))/"

function Test-TargetInFront {
    $focus = Assert-WindowFocus -ExpectedActivity $targetFocusPattern -PassThru
    return $focus.Success
}

try {
    Write-Step "1. Backing up settings.json and accessibility settings..."
    $rawSettings = Backup-DeviceSettings -DestinationPath $backupFile
    if (-not $rawSettings) { throw "Could not back up settings.json." }
    Set-DeviceAwake $true
    adb shell "input keyevent 224" | Out-Null # WAKEUP
    adb shell "wm dismiss-keyguard" | Out-Null
    Write-Success "Backup saved to $backupFile and wake lock acquired."

    Write-Step "2. Making sure the Curbox accessibility service is enabled and bound..."
    Enable-AccessibilityService | Out-Null
    if (-not (Test-AccessibilityServiceBound)) {
        Start-TestApp -PackageName "neth.iecal.curbox.debug" -ActivityName "neth.iecal.curbox.ui.activity.FragmentActivity"
        Start-Sleep -Seconds 2
        adb shell "input keyevent 3" | Out-Null
    }
    if (-not (Ensure-AccessibilityServiceBound)) {
        throw "Debug AppBlockerService did not bind."
    }
    Write-Success "AppBlockerService is bound."

    Write-Step "3. Injecting an always-denying rule for $TargetPackage..."
    $testStartTimeMs = [System.DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $appRuleSnapshot = New-DailyLimitAppRuleConfig -TargetPackage $TargetPackage -AllowedMinutes 0
    Inject-TestAppRules -AppRuleSnapshot $appRuleSnapshot -UsageGenerationStartedAtMs $testStartTimeMs
    Write-Success "Injected a rule that allows 0 minutes."

    adb shell "am force-stop $TargetPackage" | Out-Null
    adb shell "input keyevent 3" | Out-Null
    Start-Sleep -Seconds 1
    $scenarioSinceMs = Get-TestDeviceEpochTimeMs
    if (-not $scenarioSinceMs) { throw "Could not read the device clock." }

    for ($launch = 1; $launch -le $LaunchCount; $launch++) {
        Write-Step "4.$launch Launch $launch of ${LaunchCount}: denied app start, Home, then the guardian screen..."
        # Launch 1 is a cold start. Later launches keep the denied app's task in the
        # background, so they are warm starts through the launcher intent.
        Start-TestApp -PackageName $TargetPackage -ActivityName $TargetActivity
        $flow = Wait-ForDenialFlow -TargetPackage $TargetPackage -SinceMs $scenarioSinceMs -ExpectedFlows $launch
        if ($flow.Success) {
            Write-Success "Flow $launch reached the guardian screen after $($flow.ElapsedSeconds)s."
        } else {
            Write-Fail "Flow $launch did not reach the guardian screen. Focus: $($flow.Focus.RawFocus); flows=$($flow.Summary.Flows); violations=$($flow.Summary.Violations)"
            $passedAll = $false
            break
        }

        Write-Host "Holding ${HoldSeconds}s: the denied app must stay in the background..." -ForegroundColor DarkGray
        $holdWatch = [System.Diagnostics.Stopwatch]::StartNew()
        $targetCameBack = $false
        while ($holdWatch.Elapsed.TotalSeconds -lt $HoldSeconds) {
            if (Test-TargetInFront) { $targetCameBack = $true; break }
            Start-Sleep -Milliseconds 300
        }
        $holdSummary = Get-TestDeviceDenialFlowSummary -TargetPackage $TargetPackage -SinceMs $scenarioSinceMs
        if ($targetCameBack -or $holdSummary.TargetStartCount -ne $launch) {
            Write-Fail "The denied app came back while the guardian screen was open (inFront=$targetCameBack, targetStarts=$($holdSummary.TargetStartCount), expected $launch)."
            $passedAll = $false
        } else {
            Write-Success "The denied app stayed in the background for ${HoldSeconds}s."
        }
        if ($holdSummary.GuardianStartCount -ne $launch) {
            Write-Fail "The guardian screen started $($holdSummary.GuardianStartCount) times after $launch launches."
            $passedAll = $false
        }

        Write-Host "Leaving the guardian screen with BACK; nothing should reopen it..." -ForegroundColor DarkGray
        adb shell "input keyevent 4" | Out-Null
        Start-Sleep -Seconds 1
        $stillGuardian = Assert-WindowFocus -ExpectedActivity "GuardianApprovalActivity" -PassThru
        if ($stillGuardian.Success) {
            adb shell "input keyevent 3" | Out-Null
            Start-Sleep -Seconds 1
        }
        Start-Sleep -Seconds $IdleSecondsAfterBack
        $idleSummary = Get-TestDeviceDenialFlowSummary -TargetPackage $TargetPackage -SinceMs $scenarioSinceMs
        if ($idleSummary.GuardianStartCount -ne $launch -or $idleSummary.TargetStartCount -ne $launch) {
            Write-Fail "Something reopened after BACK without a launch (guardianStarts=$($idleSummary.GuardianStartCount), targetStarts=$($idleSummary.TargetStartCount), expected $launch)."
            $passedAll = $false
        } else {
            Write-Success "No reopen for ${IdleSecondsAfterBack}s after BACK."
        }
    }

    Write-Step "5. Checking the whole run from logcat..."
    $finalSummary = Get-TestDeviceDenialFlowSummary -TargetPackage $TargetPackage -SinceMs $scenarioSinceMs
    Write-Host "[DIAGNOSTIC] flows=$($finalSummary.Flows) guardianStarts=$($finalSummary.GuardianStartCount) targetStarts=$($finalSummary.TargetStartCount) violations=$($finalSummary.Violations) homeToGuardianMs=$($finalSummary.HomeToGuardianGapsMs -join ',')" -ForegroundColor DarkGray
    if ($finalSummary.Flows -eq $LaunchCount -and
        $finalSummary.GuardianStartCount -eq $LaunchCount -and
        $finalSummary.Violations -eq 0) {
        Write-Success "$LaunchCount launches gave $LaunchCount flows, one guardian screen each, no violations."
    } else {
        Write-Fail "Expected $LaunchCount flows with one guardian screen each and no violations."
        $passedAll = $false
    }
    $slowGaps = @($finalSummary.HomeToGuardianGapsMs | Where-Object { $_ -lt 0 -or $_ -gt $MaxHomeToGuardianGapMs })
    if ($slowGaps.Count -gt 0) {
        Write-Fail "Home to guardian gap outside 0..${MaxHomeToGuardianGapMs}ms: $($slowGaps -join ',')"
        $passedAll = $false
    }

    if ($passedAll) {
        Write-Host "`n>>> [TOTAL OVERLAY REPEAT DENIAL RESULT: PASS] <<<`n" -ForegroundColor Green
    } else {
        Write-Host "`n>>> [TOTAL OVERLAY REPEAT DENIAL RESULT: FAIL] Inspect logs above. <<<`n" -ForegroundColor Red
        exit 1
    }
} finally {
    Write-Step "6. Restoring settings, accessibility state, and the denied app..."
    try {
        Complete-DeviceTest -BackupPath $backupFile -TargetPackages @($TargetPackage) -AccessibilitySettings $accessibilityBackup
    } finally {
        if ([string]::IsNullOrWhiteSpace($previousAndroidSerial)) {
            Remove-Item Env:\ANDROID_SERIAL -ErrorAction SilentlyContinue
        } else {
            $env:ANDROID_SERIAL = $previousAndroidSerial
        }
    }
}
