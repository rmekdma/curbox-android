<#
.SYNOPSIS
    E2E test that manual focus mode sends the selected apps Home, on a connected device via ADB.
.DESCRIPTION
    1. Records accessibility settings and settings.json, and checks with focus mode off that the
       target app stays in front and that one Home press is counted.
    2. In both block modes (BLOCK_SELECTED, BLOCK_ALL_EXCEPT_SELECTED) the target app is blocked and
       the other app is allowed:
       the target goes Home, the other app stays, a target reopened within a second after Home goes
       Home again, and the other app opened within a second stays with a single Home.
    3. Kills the accessibility service process and checks that the target is still sent Home.
    4. Restores settings.json and accessibility settings.
    Judged from ActivityTaskManager START lines and window focus. A step whose second launch was not
    within a second is INVALID, is retried, and fails the script when no attempt is valid.
    Focus mode ends by itself after FocusSeconds, so an aborted run does not leave apps blocked.
#>

param(
    [string]$TargetPackage = "com.woodenpharm.choseonggacha",
    [string]$TargetActivity = "",
    [string]$OtherPackage = "com.initialcoms.ridi",
    [string]$OtherActivity = "",
    [string]$DeviceId = "",
    [int]$FocusSeconds = 300,
    [int]$SettleSeconds = 5,
    [int]$ReopenTrials = 3,
    [int]$MaxAttemptsPerTrial = 3,
    [int]$MaxRecoveryWaitSeconds = 30
)

$ErrorActionPreference = "Stop"

# Dot-source common device testing harness
. "$PSScriptRoot/lib/device-test-common.ps1"

# Every harness helper calls plain adb, so the device is chosen through ANDROID_SERIAL.
$previousAndroidSerial = $env:ANDROID_SERIAL
if (-not [string]::IsNullOrWhiteSpace($DeviceId)) { $env:ANDROID_SERIAL = $DeviceId }

Assert-AdbDevice
$accessibilityBackup = Backup-DeviceAccessibilitySettings

$tmpDir = Join-Path $env:TEMP "curbox_focus_mode_test"
if (-not (Test-Path $tmpDir)) {
    New-Item -ItemType Directory -Path $tmpDir | Out-Null
}
$backupFile = Join-Path $tmpDir "settings_backup.json"
$serviceProcess = "neth.iecal.curbox.debug:app_blocker_service"
$script:passedAll = $true

# The reopen steps run both launches in one device shell, so they need am start and not monkey.
function Resolve-LauncherActivity([string]$PackageName, [string]$ActivityName) {
    if (-not [string]::IsNullOrWhiteSpace($ActivityName)) { return $ActivityName }
    $output = Get-TestDeviceShellOutput -Command "cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $PackageName"
    $components = @($output -split "`r?`n" | ForEach-Object { $_.Trim() } | Where-Object { $_.StartsWith("$PackageName/") })
    if ($components.Count -eq 0) { throw "No launcher activity for $PackageName." }
    return $components[-1].Substring($PackageName.Length + 1)
}

function Get-LaunchCommand([string]$PackageName) {
    $activity = if ($PackageName -eq $TargetPackage) { $TargetActivity } else { $OtherActivity }
    return Get-TestAppLaunchCommand -PackageName $PackageName -ActivityName $activity
}

# Waits longer than the 1000ms the blocker ignores events after it pressed Home.
function Reset-ToHome {
    Invoke-TestDeviceShell -Command "input keyevent 3"
    Start-Sleep -Seconds 2
}

function Get-StepSinceMs {
    $sinceMs = Get-TestDeviceEpochTimeMs
    if (-not $sinceMs) { throw "Could not read the device clock." }
    return $sinceMs
}

function Get-StepVerdict([long]$SinceMs, [string[]]$LaunchPackages, [int]$ExpectedHomeStarts, [string]$FrontPackage, [bool]$ExpectedInFront) {
    $logcat = Get-TestDeviceShellOutput -Command 'logcat -b system -d -v epoch -s ActivityTaskManager:I'
    $focus = Assert-WindowFocus -ExpectedActivity $FrontPackage -PassThru
    return Get-FocusModeStepVerdict -LogcatText $logcat -RawFocus $focus.RawFocus -SinceMs $SinceMs `
        -LaunchPackages $LaunchPackages -ExpectedHomeStarts $ExpectedHomeStarts `
        -FrontPackage $FrontPackage -ExpectedInFront $ExpectedInFront
}

function Write-Verdict([string]$Label, $Verdict) {
    $gap = if ($null -ne $Verdict.ReopenGapMs) { ", second launch $($Verdict.ReopenGapMs)ms after Home" } else { "" }
    $text = "$Label [$($Verdict.Status)] $($Verdict.Reason)$gap"
    if ($Verdict.Status -eq "PASS") {
        Write-Success $text
    } else {
        Write-Fail $text
        $script:passedAll = $false
    }
}

function Test-OpenStep([string]$Label, [string]$Package, [int]$ExpectedHomeStarts, [bool]$ExpectedInFront) {
    Reset-ToHome
    $sinceMs = Get-StepSinceMs
    Invoke-TestDeviceShell -Command (Get-LaunchCommand $Package)
    Start-Sleep -Seconds $SettleSeconds
    Write-Verdict $Label (Get-StepVerdict -SinceMs $sinceMs -LaunchPackages @($Package) `
        -ExpectedHomeStarts $ExpectedHomeStarts -FrontPackage $Package -ExpectedInFront $ExpectedInFront)
}

# Launches the target, and as soon as logcat shows the Home it caused, launches SecondPackage.
# Both run in one device shell because a second adb call from the PC is too slow for the 1s window.
function Test-QuickSecondLaunchStep([string]$Label, [string]$SecondPackage, [int]$ExpectedHomeStarts, [bool]$ExpectedInFront) {
    $first = Get-LaunchCommand $TargetPackage
    $second = Get-LaunchCommand $SecondPackage
    $command = "s=`$(date +%s.%3N); $first >/dev/null 2>&1; i=0; while [ `$i -lt 60 ]; do " +
        "logcat -b system -d -v epoch -t `$s -s ActivityTaskManager:I | grep -q category.HOME && break; " +
        "i=`$((i+1)); sleep 0.05; done; $second >/dev/null 2>&1"
    for ($attempt = 1; $attempt -le $MaxAttemptsPerTrial; $attempt++) {
        Reset-ToHome
        $sinceMs = Get-StepSinceMs
        Invoke-TestDeviceShell -Command $command
        Start-Sleep -Seconds $SettleSeconds
        $verdict = Get-StepVerdict -SinceMs $sinceMs -LaunchPackages @($TargetPackage, $SecondPackage) `
            -ExpectedHomeStarts $ExpectedHomeStarts -FrontPackage $SecondPackage -ExpectedInFront $ExpectedInFront
        if ($verdict.Status -ne "INVALID" -or $attempt -eq $MaxAttemptsPerTrial) { break }
        Write-Host "$Label attempt $attempt was invalid, retrying: $($verdict.Reason)" -ForegroundColor Yellow
    }
    Write-Verdict $Label $verdict
}

# Returns the end time so the caller can tell that focus mode was still on when its steps finished.
function Start-FocusMode([string]$BlockMode) {
    $selected = if ($BlockMode -eq "BLOCK_SELECTED") { $TargetPackage } else { $OtherPackage }
    $endTimeMs = (Get-StepSinceMs) + ($FocusSeconds * 1000)
    Set-DeviceSettingsFields -Fields (New-FocusModeSettingsFields -SelectedPackage $selected -BlockMode $BlockMode -EndTimeMs $endTimeMs)
    Start-Sleep -Seconds 3
    return $endTimeMs
}

# An ended focus mode blocks nothing, which would let the "stays in front" checks pass for free.
function Assert-FocusStillOn([long]$EndTimeMs) {
    if ((Get-StepSinceMs) -ge $EndTimeMs) {
        Write-Fail "Focus mode ended before the steps did, so they prove nothing. Raise -FocusSeconds."
        $script:passedAll = $false
    }
}

try {
    Write-Step "1. Backing up settings.json and accessibility settings..."
    $rawSettings = Backup-DeviceSettings -DestinationPath $backupFile
    if (-not $rawSettings) { throw "Could not back up settings.json." }
    Set-DeviceAwake $true
    if (-not (Ensure-AccessibilityServiceBound)) {
        throw "Debug AppBlockerService did not bind."
    }
    $TargetActivity = Resolve-LauncherActivity -PackageName $TargetPackage -ActivityName $TargetActivity
    $OtherActivity = Resolve-LauncherActivity -PackageName $OtherPackage -ActivityName $OtherActivity

    Write-Step "2. Controls with focus mode off: the target stays in front, and one Home is counted..."
    Set-DeviceSettingsFields -Fields @{ manualFocusGroups = @(); activeManualFocusGroupId = @{ second = 0 } }
    Invoke-TestDeviceShell -Command "am force-stop $TargetPackage"
    Invoke-TestDeviceShell -Command "am force-stop $OtherPackage"
    Test-OpenStep -Label "Control: target without focus mode" -Package $TargetPackage -ExpectedHomeStarts 0 -ExpectedInFront $true
    Reset-ToHome
    $sinceMs = Get-StepSinceMs
    Invoke-TestDeviceShell -Command (Get-LaunchCommand $TargetPackage)
    Start-Sleep -Seconds 2
    Invoke-TestDeviceShell -Command "input keyevent 3"
    Start-Sleep -Seconds 2
    Write-Verdict "Control: one harness Home press" (Get-StepVerdict -SinceMs $sinceMs -LaunchPackages @($TargetPackage) `
        -ExpectedHomeStarts 1 -FrontPackage $TargetPackage -ExpectedInFront $false)
    if (-not $script:passedAll) { throw "The controls failed, so the focus mode steps would prove nothing." }

    foreach ($mode in "BLOCK_SELECTED", "BLOCK_ALL_EXCEPT_SELECTED") {
        Write-Step "3. $mode (blocked: $TargetPackage, allowed: $OtherPackage)..."
        $endTimeMs = Start-FocusMode $mode
        Test-OpenStep -Label "$mode blocked app goes Home" -Package $TargetPackage -ExpectedHomeStarts 1 -ExpectedInFront $false
        Test-OpenStep -Label "$mode allowed app stays" -Package $OtherPackage -ExpectedHomeStarts 0 -ExpectedInFront $true
        for ($trial = 1; $trial -le $ReopenTrials; $trial++) {
            Test-QuickSecondLaunchStep -Label "$mode reopen within 1s ($trial/$ReopenTrials)" `
                -SecondPackage $TargetPackage -ExpectedHomeStarts 2 -ExpectedInFront $false
        }
        Test-QuickSecondLaunchStep -Label "$mode allowed app within 1s" `
            -SecondPackage $OtherPackage -ExpectedHomeStarts 1 -ExpectedInFront $true
        Assert-FocusStillOn $endTimeMs
    }

    Write-Step "4. Killing $serviceProcess and checking that focus mode still blocks..."
    $endTimeMs = Start-FocusMode "BLOCK_SELECTED"
    Test-OpenStep -Label "Before the kill: blocked app goes Home" -Package $TargetPackage -ExpectedHomeStarts 1 -ExpectedInFront $false
    Reset-ToHome
    $initialPid = Get-DeviceProcessPid -ProcessName $serviceProcess
    if (-not $initialPid) { throw "Could not find the PID of $serviceProcess." }
    # On some devices run-as kill leaves the process alive, so this step needs the crash fallback.
    $serviceKilled = $true
    Stop-ServiceProcess -TargetPid $initialPid -ProcessName $serviceProcess -AllowCrashFallback | Out-Null
    $recoveryWatch = [System.Diagnostics.Stopwatch]::StartNew()
    $newPid = $null
    while ($recoveryWatch.Elapsed.TotalSeconds -lt $MaxRecoveryWaitSeconds) {
        $candidatePid = Get-DeviceProcessPid -ProcessName $serviceProcess
        if ($candidatePid -and $candidatePid -ne $initialPid -and (Test-AccessibilityServiceBound)) {
            $newPid = $candidatePid
            break
        }
        Start-Sleep -Milliseconds 500
    }
    if (-not $newPid) {
        throw "The service did not come back with a new PID within ${MaxRecoveryWaitSeconds}s (old PID: $initialPid)."
    }
    Write-Success "Service restarted: PID $initialPid -> $newPid."
    Start-Sleep -Seconds 3 # The new service reads focus mode from settings after it connects.
    Test-OpenStep -Label "After the kill: blocked app goes Home" -Package $TargetPackage -ExpectedHomeStarts 1 -ExpectedInFront $false
    Test-OpenStep -Label "After the kill: allowed app stays" -Package $OtherPackage -ExpectedHomeStarts 0 -ExpectedInFront $true
    Assert-FocusStillOn $endTimeMs

    if ($script:passedAll) {
        Write-Host "`n>>> [TOTAL FOCUS MODE RESULT: PASS] <<<`n" -ForegroundColor Green
    } else {
        Write-Host "`n>>> [TOTAL FOCUS MODE RESULT: FAIL] Inspect logs above. <<<`n" -ForegroundColor Red
        exit 1
    }
} finally {
    Write-Step "5. Restoring settings, accessibility state, and the test apps..."
    try {
        if ($serviceKilled) {
            # A failure here must not skip the restore below.
            try { Close-CrashLogScreen } catch { Write-Host "[WARN] Could not close the crash screen: $($_.Exception.Message)" -ForegroundColor Yellow }
        }
        Complete-DeviceTest -BackupPath $backupFile -TargetPackages @($TargetPackage, $OtherPackage) -AccessibilitySettings $accessibilityBackup
    } finally {
        if ([string]::IsNullOrWhiteSpace($previousAndroidSerial)) {
            Remove-Item Env:\ANDROID_SERIAL -ErrorAction SilentlyContinue
        } else {
            $env:ANDROID_SERIAL = $previousAndroidSerial
        }
    }
}
