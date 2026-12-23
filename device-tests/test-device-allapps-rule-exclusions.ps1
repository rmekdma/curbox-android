<#
.SYNOPSIS
    E2E test that an "all apps" rule blocks other apps but leaves Home and Curbox open.
.DESCRIPTION
    1. Records accessibility settings and settings.json, then injects a 0 minute rule
       for all apps. The rule applies only today for RuleMinutes, so a script that
       stops halfway does not leave the phone blocked.
    2. Opens the target app, which must be denied. The same measurement used for Home
       and Curbox must fail on it, which shows the rule works and the measurement can see it.
    3. After that denial flow finished, stays on Home and then on Curbox. No guardian
       screen may start, no block overlay may be drawn, and the screen must keep focus.
    4. Opens the target app again, so a rule that ended early cannot pass step 3.
    5. Removes the rule through the settings patch, then restores settings.json.
#>

param(
    [string]$TargetPackage = "com.woodenpharm.choseonggacha",
    [string]$TargetActivity = "",
    [string]$DeviceId = "",
    [int]$ObserveSeconds = 8,
    [int]$RuleMinutes = 10
)

$ErrorActionPreference = "Stop"

# Dot-source common device testing harness
. "$PSScriptRoot/lib/device-test-common.ps1"

# Every harness helper calls plain adb, so the device is chosen through ANDROID_SERIAL.
$previousAndroidSerial = $env:ANDROID_SERIAL
if (-not [string]::IsNullOrWhiteSpace($DeviceId)) { $env:ANDROID_SERIAL = $DeviceId }

Assert-AdbDevice
$accessibilityBackup = Backup-DeviceAccessibilitySettings

$tmpDir = Join-Path $env:TEMP "curbox_allapps_exclusions_test"
if (-not (Test-Path $tmpDir)) {
    New-Item -ItemType Directory -Path $tmpDir | Out-Null
}
$backupFile = Join-Path $tmpDir "settings_backup.json"
$curboxPackage = "neth.iecal.curbox.debug"
$curboxActivity = "neth.iecal.curbox.ui.activity.FragmentActivity"
$passedAll = $true
$ruleInjected = $false

# Matches only the focused window, not mFocusedApp lines.
function Get-FocusPattern([string]$Component) {
    return "mCurrentFocus=Window\{[^}]* $([regex]::Escape($Component))"
}

# Opens the target and requires the denial that the zero checks below must be able to see.
function Assert-TargetDenied([string]$Label) {
    Invoke-TestDeviceShell -Command "am force-stop $TargetPackage"
    Invoke-TestDeviceShell -Command "input keyevent 3"
    Start-Sleep -Seconds 1
    $measured = Measure-TestSurfaceBlocking -PackageName $TargetPackage -ActivityName $TargetActivity `
        -FocusPattern (Get-FocusPattern "$TargetPackage/") -ObserveSeconds $ObserveSeconds
    $flow = Wait-ForDenialFlow -TargetPackage $TargetPackage -SinceMs $measured.SinceMs
    if (-not $flow.Success) {
        throw "${Label}: the target app was not denied. Focus: $($flow.Focus.RawFocus); flows=$($flow.Summary.Flows); violations=$($flow.Summary.Violations)"
    }
    # Each zero checked on Home and Curbox needs its own count of 1 or more here.
    if ($measured.GuardianStartCount -ge 1 -and $measured.OverlayCount -ge 1) {
        Write-Success "${Label}: the target app was denied, and the open screen check fails on it as expected: $((Get-SurfaceBlockingViolations $measured) -join '; ')"
    } else {
        Write-Fail "${Label}: guardian starts=$($measured.GuardianStartCount), overlay=$($measured.OverlayCount). A count of 0 elsewhere proves nothing."
        $script:passedAll = $false
    }
}

function Assert-SurfaceOpen([string]$Label, [string]$PackageName, [string]$ActivityName, [string]$FocusPattern) {
    $measured = Measure-TestSurfaceBlocking -PackageName $PackageName -ActivityName $ActivityName `
        -FocusPattern $FocusPattern -ObserveSeconds $ObserveSeconds
    $violations = @(Get-SurfaceBlockingViolations $measured)
    if ($violations.Count -eq 0) {
        Write-Success "$Label stayed open: no guardian screen, no block overlay, focus kept in $($measured.FocusSamples) samples."
    } else {
        Write-Fail "$Label was not left open: $($violations -join '; ')"
        $script:passedAll = $false
    }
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
        Start-TestApp -PackageName $curboxPackage -ActivityName $curboxActivity
        Start-Sleep -Seconds 2
        adb shell "input keyevent 3" | Out-Null
    }
    if (-not (Ensure-AccessibilityServiceBound)) {
        throw "Debug AppBlockerService did not bind."
    }
    Write-Success "AppBlockerService is bound."

    $homeApp = Get-HomeActivityFromResolveOutput (Get-TestDeviceShellOutput -Command "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME")
    Write-Host "Default Home app: $($homeApp.PackageName)/$($homeApp.ActivityName)"

    Write-Step "3. Injecting a 0 minute rule for all apps that ends after $RuleMinutes minutes..."
    $deviceClock = Get-TestDeviceShellOutput -Command "date +'%H %M %S %w'"
    $appRuleSnapshot = New-AllAppsAppRuleConfig -DeviceClock $deviceClock -DurationMinutes $RuleMinutes
    $testStartTimeMs = [System.DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $ruleInjected = $true
    Inject-TestAppRules -AppRuleSnapshot $appRuleSnapshot -UsageGenerationStartedAtMs $testStartTimeMs
    Write-Success "Injected the all apps rule."

    Write-Step "4. Opening the target app, which the rule must deny..."
    Assert-TargetDenied -Label "Before"

    Write-Step "5. Staying on Home..."
    Assert-SurfaceOpen -Label "Home" -PackageName $homeApp.PackageName -ActivityName $homeApp.ActivityName `
        -FocusPattern (Get-FocusPattern "$($homeApp.PackageName)/")

    Write-Step "6. Staying on Curbox..."
    Assert-SurfaceOpen -Label "Curbox" -PackageName $curboxPackage -ActivityName $curboxActivity `
        -FocusPattern (Get-FocusPattern "$curboxPackage/$curboxActivity}")

    Write-Step "7. Opening the target app again, which the rule must still deny..."
    Assert-TargetDenied -Label "After"

    if ($passedAll) {
        Write-Host "`n>>> [TOTAL ALL APPS RULE EXCLUSIONS RESULT: PASS] <<<`n" -ForegroundColor Green
    } else {
        Write-Host "`n>>> [TOTAL ALL APPS RULE EXCLUSIONS RESULT: FAIL] Inspect logs above. <<<`n" -ForegroundColor Red
        exit 1
    }
} finally {
    Write-Step "8. Removing the rule and restoring settings and accessibility state..."
    $removalError = $null
    try {
        if ($ruleInjected) {
            # Through the settings patch, not the screen: the screen may be the thing that is blocked.
            try {
                Set-DeviceAppRuleSnapshot -AppRuleSnapshot @{ appGroups = @(); appRules = @() } | Out-Null
                $settings = Get-DeviceSettings -AsObject
                if (-not $settings -or -not $settings.PSObject.Properties['appRuleSnapshot']) { throw "Could not read back the stored rules." }
                $left = @($settings.appRuleSnapshot.appRules | Where-Object { $_ }).Count
                if ($left -ne 0) { throw "$left rule(s) are still stored." }
                Write-Success "Removed the all apps rule."
            } catch {
                $removalError = $_.Exception.Message
                Write-Fail "Could not remove the all apps rule: $removalError"
            }
        }
        Complete-DeviceTest -BackupPath $backupFile -TargetPackages @($TargetPackage) -AccessibilitySettings $accessibilityBackup
    } finally {
        if ([string]::IsNullOrWhiteSpace($previousAndroidSerial)) {
            Remove-Item Env:\ANDROID_SERIAL -ErrorAction SilentlyContinue
        } else {
            $env:ANDROID_SERIAL = $previousAndroidSerial
        }
    }
    if ($removalError) { throw "The all apps rule was not removed: $removalError" }
}
