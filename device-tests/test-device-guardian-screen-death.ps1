<#
.SYNOPSIS
    E2E test for a guardian screen whose process dies without closing, on a connected device via ADB.
.DESCRIPTION
    1. Installs a rule that always denies DeniedPackage and a rest rule of 1 minute for RestPackage.
    2. Opens the guardian screen through DeniedPackage and ends only the Curbox main process.
    3. RestPackage must be denied after about 1 minute. A service that still counts the dead screen
       as open sees no use of the app and never denies it.
    4. The next guardian screen for DeniedPackage must be registered, or no approval on it can finish.
    5. Restores settings.json and accessibility settings.
    -LeaveInsteadOfKill leaves the screen with BACK. It is the control run for the same timings.
#>

param(
    [string]$DeniedPackage = "com.android.calculator2",
    [string]$RestPackage = "com.google.android.deskclock",
    [string]$DeviceId = "",
    [int]$RestDenialTimeoutSeconds = 100,
    [switch]$LeaveInsteadOfKill
)

$ErrorActionPreference = "Stop"

. "$PSScriptRoot/lib/device-test-common.ps1"

$previousAndroidSerial = $env:ANDROID_SERIAL
if (-not [string]::IsNullOrWhiteSpace($DeviceId)) { $env:ANDROID_SERIAL = $DeviceId }

Assert-AdbDevice
$accessibilityBackup = Backup-DeviceAccessibilitySettings
$curboxPackage = "neth.iecal.curbox.debug"
$serviceProcess = "${curboxPackage}:app_blocker_service"

$tmpDir = Join-Path $env:TEMP "curbox_guardian_screen_death_test"
if (-not (Test-Path $tmpDir)) { New-Item -ItemType Directory -Path $tmpDir | Out-Null }
$backupFile = Join-Path $tmpDir "settings_backup.json"
$passedAll = $true

# One screen can be registered more than once, so this counts different screens.
function Get-RegisteredScreenCount([long]$SinceMs) {
    $log = Get-TestDeviceShellOutput -Command 'logcat -d -v epoch -s GuardianApprovalE2E:I'
    $screens = foreach ($line in ($log -split "`n")) {
        if ($line -match '^\s*(\d+)\.(\d{3}).*: screen_registered screen=(\S+)' -and
            [long]("$($Matches[1])$($Matches[2])") -ge $SinceMs) { $Matches[3] }
    }
    return @($screens | Select-Object -Unique).Count
}

function Wait-ForRegisteredScreens([long]$SinceMs, [int]$Expected, [int]$TimeoutSeconds = 5) {
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    do {
        $count = Get-RegisteredScreenCount -SinceMs $SinceMs
        if ($count -ge $Expected) { return $count }
        Start-Sleep -Milliseconds 300
    } while ($watch.Elapsed.TotalSeconds -lt $TimeoutSeconds)
    return $count
}

try {
    Write-Step "1. Backing up settings and waking the device..."
    if (-not (Backup-DeviceSettings -DestinationPath $backupFile)) { throw "Could not back up settings.json." }
    Set-DeviceAwake $true
    adb shell "input keyevent 224" | Out-Null
    adb shell "wm dismiss-keyguard" | Out-Null
    # A new service connection, so a screen that an earlier run left behind does not count here.
    Disable-AccessibilityService | Out-Null
    Start-Sleep -Seconds 2
    Enable-AccessibilityService | Out-Null
    if (-not (Ensure-AccessibilityServiceBound)) { throw "Debug AppBlockerService did not bind." }

    Write-Step "2. Injecting the always denying rule and the 1 minute rest rule..."
    $runId = [System.DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $snapshot = New-DailyLimitAppRuleConfig -TargetPackage $DeniedPackage -AllowedMinutes 0
    # A rule id of its own, so rest cycles stored by an earlier run do not count here.
    $rest = New-DailyLimitAppRuleConfig -TargetPackage $RestPackage -AllowedMinutes 0 `
        -RuleName "휴식 규칙" -TargetGroupId "test-rest-group" -RuleId "test-rest-rule-$runId"
    $rest.appRules[0].guardianExtraTimeAllowed = $false
    $rest.appRules[0] | Add-Member -NotePropertyName restConfig -NotePropertyValue ([PSCustomObject]@{
        usageLimitMinutes = 1
        restWindowMinutes = 60
        requiredRestMinutes = 30
    })
    $snapshot.appGroups = @($snapshot.appGroups) + @($rest.appGroups)
    $snapshot.appRules = @($snapshot.appRules) + @($rest.appRules)
    Inject-TestAppRules -AppRuleSnapshot $snapshot -UsageGenerationStartedAtMs $runId

    adb shell "am force-stop $DeniedPackage" | Out-Null
    adb shell "am force-stop $RestPackage" | Out-Null
    adb shell "input keyevent 3" | Out-Null
    Start-Sleep -Seconds 1
    $sinceMs = Get-TestDeviceEpochTimeMs

    Write-Step "3. Opening the guardian screen..."
    Start-TestApp -PackageName $DeniedPackage
    $flow = Wait-ForDenialFlow -TargetPackage $DeniedPackage -SinceMs $sinceMs
    if (-not $flow.Success) { throw "No guardian screen for $DeniedPackage. Focus: $($flow.Focus.RawFocus)" }
    if ((Wait-ForRegisteredScreens -SinceMs $sinceMs -Expected 1) -ne 1) { throw "The first guardian screen was not registered." }

    $servicePid = Get-DeviceProcessPid -ProcessName $serviceProcess
    if ($LeaveInsteadOfKill) {
        Write-Step "4. Leaving the guardian screen with BACK..."
        adb shell "input keyevent 4" | Out-Null
    } else {
        $mainPid = Get-DeviceProcessPid -ProcessName $curboxPackage
        Write-Step "4. Ending only the main process $mainPid (service $servicePid)..."
        adb shell "run-as $curboxPackage kill -9 $mainPid" | Out-Null
        Start-Sleep -Seconds 1
        if ((Get-DeviceProcessPid -ProcessName $curboxPackage) -eq $mainPid) {
            # Some devices do not let run-as signal the app. A crash also ends it without onStop.
            adb shell "am crash $mainPid" | Out-Null
        }
    }
    Start-Sleep -Seconds 3
    if ((Get-DeviceProcessPid -ProcessName $serviceProcess) -ne $servicePid) { throw "The service process changed, so this run proves nothing." }
    if (-not $LeaveInsteadOfKill -and (Get-DeviceProcessPid -ProcessName $curboxPackage) -eq $mainPid) { throw "The main process is still alive." }

    if (-not $LeaveInsteadOfKill) { Close-CrashLogScreen }
    adb shell "input keyevent 3" | Out-Null
    Start-Sleep -Seconds 1

    Write-Step "5. Using $RestPackage until the 1 minute rest rule denies it..."
    $restSinceMs = Get-TestDeviceEpochTimeMs
    Start-TestApp -PackageName $RestPackage
    $restFlow = Wait-ForDenialFlow -TargetPackage $RestPackage -SinceMs $restSinceMs -TimeoutSeconds $RestDenialTimeoutSeconds
    if ($restFlow.Success -and $restFlow.ElapsedSeconds -ge 45) {
        Write-Success "Denied after $($restFlow.ElapsedSeconds)s."
    } else {
        Write-Fail "Expected a denial after about 60s. denied=$($restFlow.Success) after $($restFlow.ElapsedSeconds)s, focus=$($restFlow.Focus.RawFocus)"
        $passedAll = $false
    }
    if ((Get-DeviceProcessPid -ProcessName $serviceProcess) -ne $servicePid) { throw "The service process changed during the rest rule wait." }

    Write-Step "6. Opening the next guardian screen for $DeniedPackage..."
    adb shell "input keyevent 3" | Out-Null
    Start-Sleep -Seconds 2
    $againSinceMs = Get-TestDeviceEpochTimeMs
    Start-TestApp -PackageName $DeniedPackage
    $againFlow = Wait-ForDenialFlow -TargetPackage $DeniedPackage -SinceMs $againSinceMs
    if (-not $againFlow.Success) { throw "No second guardian screen for $DeniedPackage. Focus: $($againFlow.Focus.RawFocus)" }
    $registered = Wait-ForRegisteredScreens -SinceMs $againSinceMs -Expected 1
    if ($registered -eq 1) {
        Write-Success "The next guardian screen was registered."
    } else {
        Write-Fail "The next guardian screen was registered $registered times, expected 1."
        $passedAll = $false
    }

    if ($passedAll) {
        Write-Host "`n>>> [TOTAL GUARDIAN SCREEN DEATH RESULT: PASS] <<<`n" -ForegroundColor Green
    } else {
        Write-Host "`n>>> [TOTAL GUARDIAN SCREEN DEATH RESULT: FAIL] Inspect logs above. <<<`n" -ForegroundColor Red
        exit 1
    }
} finally {
    Write-Step "7. Restoring settings and accessibility state..."
    try {
        Complete-DeviceTest -BackupPath $backupFile -TargetPackages @($DeniedPackage, $RestPackage) -AccessibilitySettings $accessibilityBackup
    } finally {
        if ([string]::IsNullOrWhiteSpace($previousAndroidSerial)) {
            Remove-Item Env:\ANDROID_SERIAL -ErrorAction SilentlyContinue
        } else {
            $env:ANDROID_SERIAL = $previousAndroidSerial
        }
    }
}
