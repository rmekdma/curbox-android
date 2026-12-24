<#
.SYNOPSIS
    E2E test for returning to the app after a guardian approval (overlay tickets 06, 08 and 13) on a connected device via ADB.
.DESCRIPTION
    1. Records accessibility settings and settings.json, then installs a test guardian PIN
       and an always-denying rule that allows guardian extra time.
    2. Launches the denied app and waits for the denial flow (Home, then the guardian screen).
    3. Grants 15 extra minutes from the guardian screen with the test PIN.
    4. Verifies the grant is stored, the original app comes back to the front, no block
       overlay window is drawn while it is in front, and no new Home or guardian screen starts.
    5. Restores settings.json and accessibility settings.
#>

param(
    [string]$TargetPackage = "com.woodenpharm.choseonggacha",
    [string]$TargetActivity = "",
    [string]$DeviceId = "",
    [string]$Pin = "1234",
    [int]$ObserveSeconds = 8
)

$ErrorActionPreference = "Stop"

# Dot-source common device testing harness
. "$PSScriptRoot/lib/device-test-common.ps1"

# Every harness helper calls plain adb, so the device is chosen through ANDROID_SERIAL.
$previousAndroidSerial = $env:ANDROID_SERIAL
if (-not [string]::IsNullOrWhiteSpace($DeviceId)) { $env:ANDROID_SERIAL = $DeviceId }

Assert-AdbDevice
$accessibilityBackup = Backup-DeviceAccessibilitySettings

$tmpDir = Join-Path $env:TEMP "curbox_overlay_approval_return_test"
if (-not (Test-Path $tmpDir)) {
    New-Item -ItemType Directory -Path $tmpDir | Out-Null
}
$backupFile = Join-Path $tmpDir "settings_backup.json"
$passedAll = $true
$ruleId = "test-rule-overlay-return-01"
$grantMinutes = 15

# Matches only the focused window of the app, not mFocusedApp lines.
$targetFocusPattern = "mCurrentFocus=Window\{[^}]* $([regex]::Escape($TargetPackage))/"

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

    Write-Step "3. Installing the test guardian PIN and an always-denying rule..."
    $guardianAuth = New-GuardianPinAuthConfig -Pin $Pin
    if (-not (Set-DeviceGuardianAuthConfig -GuardianAuthConfig $guardianAuth)) {
        throw "Could not set the test guardian PIN."
    }
    if (-not (Test-GuardianAuthConfig (Get-DeviceSettings -AsObject))) {
        throw "The test guardian PIN is not active in settings.json."
    }
    $testStartTimeMs = [System.DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $appRuleSnapshot = New-DailyLimitAppRuleConfig -TargetPackage $TargetPackage -AllowedMinutes 0 -RuleId $ruleId
    Inject-TestAppRules -AppRuleSnapshot $appRuleSnapshot -UsageGenerationStartedAtMs $testStartTimeMs
    Write-Success "Injected a rule that allows 0 minutes and accepts guardian extra time."

    Write-Step "4. Launching the denied app and waiting for the denial flow..."
    adb shell "am force-stop $TargetPackage" | Out-Null
    adb shell "input keyevent 3" | Out-Null
    Start-Sleep -Seconds 1
    $denialSinceMs = Get-TestDeviceEpochTimeMs
    if (-not $denialSinceMs) { throw "Could not read the device clock." }
    # Control for step 7: the same count must see the overlay while the denial shows it.
    $overlayAtDenial = Start-TestAppSamplingBlockOverlay -PackageName $TargetPackage -ActivityName $TargetActivity
    if ($overlayAtDenial -ge 1) {
        Write-Success "Counted $overlayAtDenial block overlay window(s) during the denial."
    } else {
        Write-Fail "No sample saw the block overlay during the denial, so a count of 0 later proves nothing."
        $passedAll = $false
    }
    $flow = Wait-ForDenialFlow -TargetPackage $TargetPackage -SinceMs $denialSinceMs
    if ($flow.Success) {
        Write-Success "The denied app went Home and the guardian screen opened after $($flow.ElapsedSeconds)s."
    } else {
        throw "The denial flow did not finish. Focus: $($flow.Focus.RawFocus); flows=$($flow.Summary.Flows); violations=$($flow.Summary.Violations)"
    }

    Write-Step "5. Granting $grantMinutes extra minutes from the guardian screen..."
    $ui = Wait-For-UI "approval_add_time|Change extra time|추가 시간 변경" 8
    $clicked = Tap-Node $ui 'resource-id="neth.iecal.curbox.debug:id/approval_add_time"' "Change extra time button" -Optional
    if (-not $clicked) { $clicked = Tap-Node $ui 'text="추가 시간 변경"' "추가 시간 변경 텍스트" -Optional }
    if (-not $clicked) { $clicked = Tap-Node $ui 'text="Change extra time"' "Change extra time text" }
    $ui = Wait-For-UI "additional_minutes_input" 8
    # The form opens on the denying rule, and this test has only that one rule.
    $inputNode = Get-NodeBounds $ui 'resource-id="neth.iecal.curbox.debug:id/additional_minutes_input"'
    if (-not $inputNode.Found) { throw "Could not find the extra minutes input." }
    Invoke-TestDeviceShell -Command "input tap $($inputNode.X) $($inputNode.Y)"
    Start-Sleep -Milliseconds 300
    Invoke-TestDeviceShell -Command "input text $grantMinutes"
    Start-Sleep -Milliseconds 500
    if ((Get-TestDeviceShellOutput -Command "dumpsys input_method") -match 'mInputShown=true') {
        Invoke-TestDeviceShell -Command "input keyevent 4"
        Start-Sleep -Milliseconds 300
    }
    $ui = Dump-UI
    $approvalSinceMs = Get-TestDeviceEpochTimeMs
    $applied = Tap-Node $ui 'resource-id="android:id/button1"' "Apply button" -Optional
    if (-not $applied) { $applied = Tap-Node $ui 'text="적용"' "적용 버튼" -Optional }
    if (-not $applied) { $applied = Tap-Node $ui 'text="Apply"' "Apply button (English)" }
    if (-not (Submit-GuardianPin -PinValue $Pin)) { throw "Could not submit the guardian PIN." }
    Write-Success "Submitted the grant and the guardian PIN."

    Write-Step "6. Verifying the grant is stored..."
    $expectedMillis = [long]($grantMinutes * 60 * 1000)
    $grantWait = [System.Diagnostics.Stopwatch]::StartNew()
    $grantStored = $false
    do {
        $settingsAfter = Get-DeviceSettings -AsObject
        $grants = @($settingsAfter.appRuleOverrideState.grants | Where-Object { $_ -and $_.ruleId -eq $ruleId })
        $grantStored = ($grants.Count -eq 1 -and $grants[0].grantedMillis -eq $expectedMillis)
        if (-not $grantStored) { Start-Sleep -Milliseconds 500 }
    } while (-not $grantStored -and $grantWait.Elapsed.TotalSeconds -lt 10)
    if ($grantStored) {
        Write-Success "DataStore recorded $grantMinutes minutes for the rule."
    } else {
        Write-Fail "The $grantMinutes minute grant was not stored. Grants: $($settingsAfter.appRuleOverrideState.grants | ConvertTo-Json -Compress)"
        $passedAll = $false
    }

    Write-Step "7. Verifying the original app returns without the block overlay..."
    $targetFocus = Wait-ForWindowFocus -ExpectedActivity $targetFocusPattern -TimeoutSeconds 10 -PollIntervalMilliseconds 200
    if ($targetFocus.Success) {
        Write-Success "The original app is in front again."
    } else {
        Write-Fail "The original app did not return. Focus: $($targetFocus.RawFocus)"
        $passedAll = $false
    }

    $observe = [System.Diagnostics.Stopwatch]::StartNew()
    $overlaySamples = 0
    $overlaySeen = 0
    $leftTheApp = 0
    while ($observe.Elapsed.TotalSeconds -lt $ObserveSeconds) {
        $overlaySamples++
        if ((Get-TestDeviceBlockOverlayCount) -gt 0) { $overlaySeen++ }
        if (-not (Assert-WindowFocus -ExpectedActivity $targetFocusPattern -PassThru).Success) { $leftTheApp++ }
        Start-Sleep -Milliseconds 300
    }
    if ($overlaySeen -eq 0 -and $leftTheApp -eq 0) {
        Write-Success "No block overlay window and no focus change in $overlaySamples samples over ${ObserveSeconds}s."
    } else {
        Write-Fail "Observed overlay in $overlaySeen and lost the app focus in $leftTheApp of $overlaySamples samples."
        $passedAll = $false
    }

    $afterApproval = Get-TestDeviceDenialFlowSummary -TargetPackage $TargetPackage -SinceMs $approvalSinceMs
    if ($afterApproval.GuardianStartCount -eq 0 -and $afterApproval.HomeStartCount -eq 0) {
        Write-Success "No Home and no guardian screen started after the approval."
    } else {
        Write-Fail "After the approval Home started $($afterApproval.HomeStartCount) time(s) and the guardian screen $($afterApproval.GuardianStartCount) time(s)."
        $passedAll = $false
    }

    if ($passedAll) {
        Write-Host "`n>>> [TOTAL OVERLAY APPROVAL RETURN RESULT: PASS] <<<`n" -ForegroundColor Green
    } else {
        Write-Host "`n>>> [TOTAL OVERLAY APPROVAL RETURN RESULT: FAIL] Inspect logs above. <<<`n" -ForegroundColor Red
        exit 1
    }
} finally {
    Write-Step "8. Restoring settings, accessibility state, and the target app..."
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
