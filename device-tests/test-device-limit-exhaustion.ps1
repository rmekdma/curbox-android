<#
.SYNOPSIS
    End-to-end test script for real-time Daily Limit Exhaustion on a connected device via ADB.
.DESCRIPTION
    1. Backs up original settings.json from device using device-test-common.
    2. Ensures device is awake (Set-DeviceAwake $true).
    3. Injects test AppRule configuration with a 1-minute daily allowance limit and resets tracking epoch.
    4. Launches target app in advance and verifies it is running unblocked in the foreground.
    5. Uses the app for about 20 seconds, turns the screen off for 45 seconds, turns it on, and requires the
       app in front again. The block must not come earlier than the allowance plus the measured screen off time.
    6. Verifies that upon exhausting the 1-minute allowance, the accessibility service recheck and wake scheduler
       automatically trigger GuardianApprovalActivity in real time without delay.
    7. Verifies that the lock screen UI correctly displays the '허용 시간 초과' (Available time exhausted / 사용 가능 시간 소진) reason.
    8. Restores original settings.json, reverts stay-awake state, and cleans up.
#>

param(
    [string]$TargetPackage = "com.woodenpharm.choseonggacha",
    [string]$TargetActivity = "",
    [int]$AllowedMinutes = 1,
    [int]$MaxWaitSeconds = 95,
    [int]$UseSecondsBeforeScreenOff = 20,
    [int]$ScreenOffSeconds = 45
)

$ErrorActionPreference = "Stop"

# Dot-source common device testing harness
. "$PSScriptRoot/lib/device-test-common.ps1"

Assert-AdbDevice
$accessibilityBackup = Backup-DeviceAccessibilitySettings

$tmpDir = Join-Path $env:TEMP "curbox_limit_exhaustion_test"
if (-not (Test-Path $tmpDir)) {
    New-Item -ItemType Directory -Path $tmpDir | Out-Null
}

$backupFile = Join-Path $tmpDir "settings_backup.json"
$passedAll = $true

try {
    Write-Step "0. Ensuring device is awake..."
    Set-DeviceAwake $true
    Start-Sleep -Seconds 1

    Write-Step "1. Backing up device settings.json..."
    $rawSettings = Backup-DeviceSettings -DestinationPath $backupFile
    Write-Success "Backup saved to $backupFile"

    Write-Step "1a. Ensuring the accessibility service is bound before measuring usage..."
    Enable-AccessibilityService | Out-Null
    $serviceWait = [System.Diagnostics.Stopwatch]::StartNew()
    $serviceBound = $false
    while ($serviceWait.Elapsed.TotalSeconds -lt 15) {
        if (Test-AccessibilityServiceBound) {
            $serviceBound = $true
            break
        }
        Start-Sleep -Milliseconds 500
    }
    if (-not $serviceBound) {
        throw "Curbox AppBlockerService did not bind; daily-limit enforcement cannot be measured."
    }
    Write-Success "Curbox AppBlockerService is bound and ready for the daily-limit test."

    Write-Step "2. Crafting and injecting AppRule with ${AllowedMinutes}-minute Daily Allowance limit..."
    $appRuleSnapshot = New-DailyLimitAppRuleConfig `
        -TargetPackage $TargetPackage `
        -AllowedMinutes $AllowedMinutes `
        -RuleName "일일 허용량 제한"

    $testEpochMs = [System.DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    Inject-TestAppRules -AppRuleSnapshot $appRuleSnapshot -UsageGenerationStartedAtMs $testEpochMs
    Write-Success "Test AppRule configuration injected with usage epoch $testEpochMs."

    Write-Step "3. Launching Target App ($TargetPackage) - Expecting Unblocked initially..."
    adb shell "am force-stop $TargetPackage" | Out-Null
    Start-Sleep -Milliseconds 500
    # Read before the launch so the denial flow keeps the launch START line.
    $limitSinceMs = Get-TestDeviceEpochTimeMs
    Start-TestApp -PackageName $TargetPackage -ActivityName $TargetActivity

    $launchSw = [System.Diagnostics.Stopwatch]::StartNew()
    $targetFocused = $false
    while ($launchSw.Elapsed.TotalSeconds -lt 8) {
        $focus = Assert-WindowFocus -ExpectedActivity $TargetPackage -PassThru
        if ($focus.Success -and $focus.RawFocus -notmatch "GuardianApprovalActivity") {
            $targetFocused = $true
            break
        }
        Start-Sleep -Milliseconds 500
    }

    if ($targetFocused) {
        Write-Success "Target app is running unblocked in foreground initially."
    } else {
        Write-Fail "Target app failed to enter foreground or was prematurely blocked. Current focus: $($focus.RawFocus)"
        $passedAll = $false
    }

    $pollSw = [System.Diagnostics.Stopwatch]::StartNew()
    # The lower bound starts here, after the app is seen in front, so a slow launch cannot loosen it.
    $usageSinceMs = Get-TestDeviceEpochTimeMs

    Write-Step "3a. Using the app for ${UseSecondsBeforeScreenOff}s, then turning the screen off for ${ScreenOffSeconds}s..."
    Start-Sleep -Seconds $UseSecondsBeforeScreenOff
    $beforeOff = Assert-WindowFocus -ExpectedActivity $TargetPackage -PassThru
    if (-not (Test-TargetAppFocused -RawFocus $beforeOff.RawFocus -PackageName $TargetPackage)) {
        Write-Fail "Target app was not in front just before the screen went off. Focus: $($beforeOff.RawFocus)"
        $passedAll = $false
    }

    Invoke-TestDeviceShell -Command "input keyevent 223" # SLEEP
    $offWatch = [System.Diagnostics.Stopwatch]::StartNew()
    $wakefulness = Get-DeviceWakefulness
    while (-not (Test-DeviceScreenOff $wakefulness) -and $offWatch.Elapsed.TotalSeconds -lt 5) {
        Start-Sleep -Milliseconds 500
        $wakefulness = Get-DeviceWakefulness
    }
    if (-not (Test-DeviceScreenOff $wakefulness)) { throw "The screen did not turn off (mWakefulness=$wakefulness)." }
    # The measured interval starts after the screen is seen off and ends before wake, so it is never too long.
    $screenOffMs = Get-TestDeviceEpochTimeMs

    for ($slept = 0; $slept -lt $ScreenOffSeconds; $slept += 5) {
        Start-Sleep -Seconds ([math]::Min(5, $ScreenOffSeconds - $slept))
        $wakefulness = Get-DeviceWakefulness
        if (-not (Test-DeviceScreenOff $wakefulness)) { throw "The screen did not stay off (mWakefulness=$wakefulness)." }
    }
    $screenOnMs = Get-TestDeviceEpochTimeMs

    Invoke-TestDeviceShell -Command "input keyevent 224" # WAKEUP
    Invoke-TestDeviceShell -Command "wm dismiss-keyguard"
    # mFocusedApp still names the app while the screen is off, so require the focused window.
    $wakeWatch = [System.Diagnostics.Stopwatch]::StartNew()
    do {
        Start-Sleep -Milliseconds 500
        $afterWake = Assert-WindowFocus -ExpectedActivity $TargetPackage -PassThru
        $targetBack = Test-TargetAppFocused -RawFocus $afterWake.RawFocus -PackageName $TargetPackage
    } while (-not $targetBack -and $wakeWatch.Elapsed.TotalSeconds -lt 5)
    if ($targetBack) {
        Write-Success "Target app is in front again after the screen turned on."
    } else {
        Write-Fail "Target app is not in front after the screen turned on. Focus: $($afterWake.RawFocus)"
        $passedAll = $false
    }

    $waitLimitSeconds = $MaxWaitSeconds + $ScreenOffSeconds
    Write-Step "4. Accumulating usage and monitoring for real-time Limit Exhaustion interception (up to ${waitLimitSeconds}s)..."
    Write-Host "Allowed time: ${AllowedMinutes} minute(s). Expecting GuardianApprovalActivity around $($AllowedMinutes * 60 + $ScreenOffSeconds) seconds after launch." -ForegroundColor Cyan

    $intercepted = $false
    $lastFocus = ""

    while ($pollSw.Elapsed.TotalSeconds -lt $waitLimitSeconds) {
        $focusCheck = Assert-WindowFocus -ExpectedActivity "GuardianApprovalActivity" -PassThru
        $lastFocus = $focusCheck.RawFocus
        if ($focusCheck.Success) {
            $intercepted = $true
            $blockedMs = Get-TestDeviceEpochTimeMs
            $elapsed = [math]::Round($pollSw.Elapsed.TotalSeconds, 1)
            Write-Success "GuardianApprovalActivity successfully intercepted screen after ${elapsed}s! Focus: $lastFocus"

            # The denied app must have been sent Home before the guardian screen opened.
            $limitFlow = Wait-ForDenialFlow -TargetPackage $TargetPackage -SinceMs $limitSinceMs -TimeoutSeconds 5
            if ($limitFlow.Success -and $limitFlow.Summary.Violations -eq 0) {
                Write-Success "Denial flow verified: Home, then GuardianApprovalActivity (gap $($limitFlow.Summary.HomeToGuardianGapsMs -join ',') ms)."
            } else {
                Write-Fail "Denial flow not observed after the limit ended (flows=$($limitFlow.Summary.Flows), violations=$($limitFlow.Summary.Violations))."
                $passedAll = $false
            }

            # Lower bound: the allowance of use plus the time the screen was off.
            $timeCheck = Get-LimitBlockTimeCheck -LaunchMs $usageSinceMs -ScreenOffMs $screenOffMs -ScreenOnMs $screenOnMs `
                -BlockedMs $blockedMs -AllowedMinutes $AllowedMinutes -RequiredOffSeconds $ScreenOffSeconds
            if ($timeCheck.Success) {
                Write-Success "Usage time verified: blocked $($timeCheck.ElapsedSeconds)s of measured time, at least $($timeCheck.MinSeconds)s with $($timeCheck.ScreenOffSeconds)s screen off."
            } else {
                Write-Fail $timeCheck.Reason
                $passedAll = $false
            }
            break
        }

        # Check that target package maintains active foreground while waiting for limit exhaustion
        $targetCheck = Assert-WindowFocus -ExpectedActivity $TargetPackage -PassThru
        if (-not $targetCheck.Success) {
            Write-Host "Warning: Target app ($TargetPackage) temporarily lost top focus. Current: $($targetCheck.RawFocus)" -ForegroundColor Yellow
        }

        $currentElapsed = [int]$pollSw.Elapsed.TotalSeconds
        if ($currentElapsed % 10 -eq 0 -and $currentElapsed -gt 0) {
            Write-Host "Accumulating usage: ${currentElapsed}s / ${waitLimitSeconds}s (current focus: $lastFocus)"
            $serviceBoundNow = Test-AccessibilityServiceBound
            $enabledAccessibilityNow = Get-DeviceSecureSetting -Name "enabled_accessibility_services"
            Write-Host "[DIAGNOSTIC] Accessibility service at ${currentElapsed}s: bound=$serviceBoundNow; enabled=$($enabledAccessibilityNow -match 'AppBlockerService')"
        }
        Start-Sleep -Milliseconds 1000
    }

    if ($intercepted) {
        Write-Step "5. Verifying lock reason on GuardianApprovalActivity UI..."
        $lockReasonFound = Wait-For-UI -Pattern "사용 가능 시간 소진|Available time exhausted" -TimeoutSeconds 10
        if ($lockReasonFound) {
            Write-Success "Lock screen correctly displays '허용 시간 초과' ('사용 가능 시간 소진' / 'Available time exhausted') reason!"
        } else {
            $uiDump = Dump-UI
            Write-Fail "Lock screen does not display expected limit exhaustion reason. UI dump preview: $($uiDump.Substring(0, [math]::Min(500, $uiDump.Length)))"
            $passedAll = $false
        }

        $diagnosticScript = Join-Path (Split-Path -Parent $PSScriptRoot) ".scratch\diagnose-limit-ledger.py"
        $pythonPath = "C:\Users\DELL\.pixi\bin\python.exe"
        if ((Test-Path -LiteralPath $diagnosticScript) -and (Test-Path -LiteralPath $pythonPath)) {
            Write-Host "[DIAGNOSTIC] Capturing the successful test rule, service, focus, and ledger before cleanup..." -ForegroundColor Cyan
            $diagnosticTemp = Join-Path (Split-Path -Parent $PSScriptRoot) ".scratch\limit-ledger-probe-temp"
            if (-not (Test-Path -LiteralPath $diagnosticTemp)) {
                New-Item -ItemType Directory -Path $diagnosticTemp | Out-Null
            }
            & $pythonPath $diagnosticScript --serial $env:ANDROID_SERIAL --package $TargetPackage
        }
    } else {
        Write-Fail "GuardianApprovalActivity did NOT intercept within ${waitLimitSeconds}s. Last focus: $lastFocus"
        $passedAll = $false

        $diagnosticScript = Join-Path (Split-Path -Parent $PSScriptRoot) ".scratch\diagnose-limit-ledger.py"
        $pythonPath = "C:\Users\DELL\.pixi\bin\python.exe"
        if ((Test-Path -LiteralPath $diagnosticScript) -and (Test-Path -LiteralPath $pythonPath)) {
            Write-Host "[DIAGNOSTIC] Capturing the test rule, service, foreground focus, and Chrome session ledger before cleanup..." -ForegroundColor Cyan
            $diagnosticTemp = Join-Path (Split-Path -Parent $PSScriptRoot) ".scratch\limit-ledger-probe-temp"
            if (-not (Test-Path -LiteralPath $diagnosticTemp)) {
                New-Item -ItemType Directory -Path $diagnosticTemp | Out-Null
            }
            & $pythonPath $diagnosticScript --serial $env:ANDROID_SERIAL --package $TargetPackage
        }
    }

    Write-Step "6. Final Result Summary"
    if ($passedAll) {
        Write-Host "
=================================================================================" -ForegroundColor Green
        Write-Host ">>> [TOTAL LIMIT EXHAUSTION RESULT: PASS] Real-time Exhaustion verified! <<<" -ForegroundColor Green
        Write-Host "=================================================================================
" -ForegroundColor Green
    } else {
        Write-Host "
=================================================================================" -ForegroundColor Red
        Write-Host ">>> [TOTAL LIMIT EXHAUSTION RESULT: FAIL] Checks failed. Inspect logs above. <<<" -ForegroundColor Red
        Write-Host "=================================================================================
" -ForegroundColor Red
        exit 1
    }

} finally {
    # A failure during the screen off phase must not leave the screen off.
    try {
        Invoke-TestDeviceShell -Command "input keyevent 224"
        Invoke-TestDeviceShell -Command "wm dismiss-keyguard"
    } catch {
        Write-Host "[WARN] Could not turn the screen on: $($_.Exception.Message)" -ForegroundColor Yellow
    }
    Write-Step "Cleanup: Restoring original settings, stopping app, and resetting awake state..."
    Complete-DeviceTest -BackupPath $backupFile -TargetPackages @($TargetPackage) -AccessibilitySettings $accessibilityBackup
    Write-Success "Cleanup completed: original settings restored, target app stopped, returned to home."
}
