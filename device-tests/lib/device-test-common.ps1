<#
.SYNOPSIS
    Common device testing harness library for Curbox ADB-based E2E tests.
.DESCRIPTION
    Provides shared helper functions across device test scripts:
    - Assert-AdbDevice: Verify connected ADB device
    - Start-TestApp: Launch a package by activity or its launcher intent
    - Backup-DeviceAccessibilitySettings: Capture secure accessibility settings
    - Restore-DeviceAccessibilitySettings: Restore secure accessibility settings
    - Set-DeviceAwake: Control stay-awake state (svc power stayon true/false)
    - Get-DeviceSettings: Read settings.json from device as raw string or PSCustomObject
    - Backup-DeviceSettings: Safely back up settings.json from device
    - Restore-DeviceSettings: Restore settings.json, broadcast refreshes, and sync cache
    - Inject-TestAppRules: Inject test rules JSON via broadcast seam
    - Clear-TestAppRules: Clear test rule overrides and refresh
    - Dump-UI: UIAutomator dump with retry logic
    - Wait-For-UI: Wait until UIAutomator dump matches expected pattern
    - Get-NodeBounds: Parse bounding rectangle coordinates from UI dump
    - Tap-Node: Locate and tap UI element
    - Assert-WindowFocus: Assert current focused activity on device
    - New-GuardianPinAuthConfig: Generate PBKDF2 salt/verifier GuardianAuthConfig object
    - New-TestAppGroup: Generate AppRuleAppGroup object with default membership history
    - New-ContributorAppRuleConfig: Generate AppRuleSnapshot with contributor condition rule
    - New-GuardianExtraTimePickerAppRuleConfig: Generate blocking, unrelated, and future-window rules
    - New-TimeRangeAppRuleConfig: Generate AppRuleSnapshot with timeRanges schedule rule
    - New-DailyLimitAppRuleConfig: Generate AppRuleSnapshot with daily allowance limit rule
    - Get-DeviceTimeInfo: Query and calculate device local time in minutes and seconds
    - Wait-DeviceMinute: Wait until device reaches target minute
    - Set-DeviceUsageGeneration: Reset useDay session generation to start fresh tracking epoch
    - Test-AppRuleSkip: Verify whether a rule skip override is recorded and active
    - Test-GuardianAuthConfig: Verify whether a guardian auth config or settings object has active credentials
    - Reset-DeviceTestBaseline: Clear guardian password, app rules, overrides, rollover pools and pending rule changes, then verify
    - Set-DeviceGuardianAuthConfig: Inject GuardianAuthConfig into device settings.json with proper 660 permissions and broadcast refresh
    - Set-DeviceUseDayResetTime: Update the test device use-day reset clock and refresh the blocker
    - Get-DeviceProcessPid: Query running process PID from ps/ps -ef
    - Test-AccessibilityServiceBound: Verify that the accessibility service is bound and not marked as crashed
    - Close-CrashLogScreen: Close the crash screen that a killed service leaves in the Curbox task
    - Stop-ServiceProcess: Terminate or induce crash on target process PID
    - Restart-DeviceAccessibilityServiceIfEnabled: Rebind the service only when it was enabled in the saved baseline
    - Enable-AccessibilityService: Ensure accessibility service is enabled in secure settings
    - Disable-AccessibilityService: Temporarily remove Curbox while preserving other accessibility services
    - New-RolloverAppRuleConfig: Generate AppRuleSnapshot with rolloverEnabled and unlockDays
    - New-RuleRolloverPool: Generate RuleRolloverPool PSCustomObject
    - Test-AppRuleGuardianGrant: Verify whether an AppRuleGuardianGrant is recorded in override state
    - Get-RuleRolloverPool: Query RuleRolloverPool object from Settings or AppRuleRolloverState
    - Set-DeviceRolloverState: Inject AppRuleRolloverState into device settings.json with 660 permissions and broadcast refresh
    - Set-DeviceAppRuleSnapshot: Persist AppRuleSnapshot for main-app UI tests
    - Submit-GuardianPin: Enter and submit guardian PIN in password dialog via UIAutomator
    - Get-DenialFlowSummary: Count denial flows (target START, Home, guardian START) in ActivityTaskManager logcat text
    - Get-TestDeviceDenialFlowSummary: Read that logcat from the device and summarize it
    - Wait-ForDenialFlow: Wait for a finished denial flow after a start time and guardian focus
    - Get-BlockOverlayWindowCount: Count block overlay windows (ty=ACCESSIBILITY_OVERLAY or 2032) in a window dump
    - Get-TestDeviceBlockOverlayCount: Read the window dump from the device and count block overlay windows
    - Start-TestAppSamplingBlockOverlay: Launch an app and count block overlay windows while the denial shows them
    - Test-TargetAppFocused: Require the app itself in the focused window
    - Get-EarlyGuardianStartCount: Count guardian screen starts before a planned time
    - Get-GuardianCurrentTotalMinutes: Read the current total from the grant form UI dump
    - Test-ToastFromPackage: Find one toast record with the package and message
    - Get-GuardianDenialRuleNames: List the rules on the newest guardian screen log line
    - Get-DeviceWakefulness: Read mWakefulness from the power service
    - Test-DeviceScreenOff: Require a known wakefulness other than Awake
    - Get-LimitBlockTimeCheck: Require a limit block no earlier than the allowance plus the screen off time
    - New-AllAppsAppRuleConfig: Build a 0 minute all apps rule that stops applying after a few minutes
    - Get-HomeActivityFromResolveOutput: Read the default Home activity from resolve-activity --brief
    - Measure-TestSurfaceBlocking: Open a screen and count overlay windows, guardian starts and focus misses
    - Get-SurfaceBlockingViolations: Say why a measured screen was not left alone
#>

# Optional script-scoped command seams keep helper tests offline. Production runs
# leave these unset and use adb; Pester assigns in-memory handlers instead.
$script:DeviceTestShellHandler = $null
$script:DeviceTestShellOutputHandler = $null
$script:DeviceTestFilePushHandler = $null
$script:DeviceTestTempStringPushHandler = $null
$script:DeviceTestSettingsReader = $null
$script:DeviceTestSecureSettingReader = $null
$script:DeviceTestUiWaitHandler = $null
$script:DeviceTestPinUiDumpHandler = $null
$script:DeviceTestSettingsBackupPath = $null

function Write-Step([string]$Msg) {
    Write-Host "`n====> $Msg" -ForegroundColor Cyan
}

function Write-Success([string]$Msg) {
    Write-Host "[PASS] $Msg" -ForegroundColor Green
}

function Write-Fail([string]$Msg) {
    Write-Host "[FAIL] $Msg" -ForegroundColor Red
}

function Assert-AdbDevice {
    $device = (adb devices | Select-String -Pattern "device$")
    if (-not $device) {
        Write-Error "No connected adb device found!"
    }
}

function Get-TestAppLaunchCommand(
    [string]$PackageName,
    [string]$ActivityName = "",
    [string]$IntentArguments = ""
) {
    if ([string]::IsNullOrWhiteSpace($PackageName)) {
        Write-Error "PackageName is required to launch a test app."
    }

    if ([string]::IsNullOrWhiteSpace($ActivityName)) {
        if (-not [string]::IsNullOrWhiteSpace($IntentArguments)) {
            Write-Error "IntentArguments require an explicit ActivityName."
        }
        return "monkey -p $PackageName 1"
    }

    $activity = $ActivityName.Trim()
    if ($activity.StartsWith(".")) {
        $activity = "$PackageName$activity"
    }
    $command = "am start -n $PackageName/$activity"
    if (-not [string]::IsNullOrWhiteSpace($IntentArguments)) {
        $command += " $($IntentArguments.Trim())"
    }
    return $command
}

function Start-TestApp(
    [string]$PackageName,
    [string]$ActivityName = "",
    [string]$IntentArguments = ""
) {
    $launchCommand = Get-TestAppLaunchCommand -PackageName $PackageName -ActivityName $ActivityName -IntentArguments $IntentArguments
    Invoke-TestDeviceShell -Command $launchCommand
}

function Get-DeviceGlobalSetting([string]$Name) {
    if ($Name -ne 'stay_on_while_plugged_in') { throw 'Unsupported global setting.' }
    $value = (Get-TestDeviceShellOutput -Command "settings get global $Name").Trim()
    if ($value -notmatch '^(null|[0-9]+)$') { throw "Cannot read global setting $Name." }
    return $value
}
function Set-DeviceGlobalSetting([string]$Name, [string]$Value) {
    if ($Name -ne 'stay_on_while_plugged_in' -or $Value -notmatch '^(null|[0-9]+)$') { throw 'Invalid global setting or value.' }
    if ($Value -eq 'null') { Invoke-TestDeviceShell -Command "settings delete global $Name" }
    else { Invoke-TestDeviceShell -Command "settings put global $Name $Value" }
    if ((Get-DeviceGlobalSetting $Name) -ne $Value) { throw "Failed to set global setting $Name." }
}

function Backup-DeviceAccessibilitySettings {
    $enabledServices = Get-DeviceSecureSetting -Name "enabled_accessibility_services"
    $accessibilityEnabled = Get-DeviceSecureSetting -Name "accessibility_enabled"
    return [PSCustomObject]@{
        EnabledServices = $enabledServices
        AccessibilityEnabled = $accessibilityEnabled
    }
}

function Get-DeviceSecureSetting([string]$Name) {
    if ($script:DeviceTestSecureSettingReader -is [scriptblock]) {
        return (& $script:DeviceTestSecureSettingReader $Name)
    }
    return (adb shell "settings get secure $Name" | Out-String).Trim()
}

function Get-DeviceAccessibilityRestoreCommands($AccessibilitySettings) {
    if (-not $AccessibilitySettings) {
        Write-Error "Accessibility settings backup is required."
    }

    $commands = @()
    $settings = @(
        @{ Name = "enabled_accessibility_services"; Value = [string]$AccessibilitySettings.EnabledServices },
        @{ Name = "accessibility_enabled"; Value = [string]$AccessibilitySettings.AccessibilityEnabled }
    )
    foreach ($setting in $settings) {
        if ([string]::IsNullOrWhiteSpace($setting.Value) -or $setting.Value -eq "null") {
            $commands += "settings delete secure $($setting.Name)"
        } else {
            $commands += "settings put secure $($setting.Name) $($setting.Value)"
        }
    }
    return ,$commands
}

function Restore-DeviceAccessibilitySettings($AccessibilitySettings) {
    $commands = Get-DeviceAccessibilityRestoreCommands -AccessibilitySettings $AccessibilitySettings
    foreach ($command in $commands) {
        Invoke-TestDeviceShell -Command $command
    }
}

# Before 7.3, PowerShell passes a native argument without escaping the double quotes in it.
function ConvertTo-NativeArgument([string]$Value) {
    if ($PSVersionTable.PSVersion -ge [version]'7.3') { return $Value }
    return $Value -replace '(\\*)"', '$1$1\"'
}

function Invoke-TestDeviceShell([string]$Command) {
    if ($script:DeviceTestShellHandler -is [scriptblock]) {
        & $script:DeviceTestShellHandler $Command | Out-Null
        return
    }
    adb shell (ConvertTo-NativeArgument $Command) | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "adb shell failed ($LASTEXITCODE): $Command" }
}

function Get-TestDeviceShellOutput([string]$Command) {
    if ($script:DeviceTestShellOutputHandler -is [scriptblock]) {
        return (& $script:DeviceTestShellOutputHandler $Command | Out-String).TrimEnd()
    }
    return (adb shell (ConvertTo-NativeArgument $Command) | Out-String).TrimEnd()
}

function Get-ActivityTaskStateFromDump([string]$Dump, [string]$PackageName, [string]$ActivityName) {
    $basePackage = $PackageName -replace '\.debug$', ''
    $shortName = if ($ActivityName.StartsWith("$basePackage.")) {
        $ActivityName.Substring($basePackage.Length)
    } else { $ActivityName }
    $component = [regex]::Escape("$PackageName/") + '(?:' +
        [regex]::Escape($ActivityName) + '|' + [regex]::Escape($shortName) + ')'
    $heading = '(?m)^[ \t]*(?:\*[ \t]*)?Hist[ \t]+#\d+:[ \t]*'
    $records = [regex]::Split($Dump, $heading)
    foreach ($record in ($records | Select-Object -Skip 1)) {
        $match = [regex]::Match($record, "\AActivityRecord\{[^\r\n]*$component\b[^\r\n]*\bt(?<task>\d+)(?:,[^{}]*)?\}")
        if (-not $match.Success) { continue }
        $record = [regex]::Split($record, '(?m)^[ \t]*\*[ \t]*Task\{')[0]
        $state = [regex]::Match($record, '(?m)\bstate=(?<state>[A-Z_]+)\b')
        if (-not $state.Success) { return $null }
        return [pscustomobject]@{
            TaskId = $match.Groups['task'].Value
            State = $state.Groups['state'].Value
            Record = $record
        }
    }
    return $null
}

function Get-TestDeviceEpochTimeMs {
    $timestamp = Get-TestDeviceShellOutput -Command "date +%s%3N"
    if ($timestamp -notmatch '^\d{13}$') {
        return $null
    }
    return [long]$timestamp
}

function Push-TestDeviceFile([string]$LocalPath, [string]$RemotePath) {
    if ($script:DeviceTestFilePushHandler -is [scriptblock]) {
        & $script:DeviceTestFilePushHandler $LocalPath $RemotePath | Out-Null
        return
    }
    adb push $LocalPath $RemotePath | Out-Null
}

function Complete-DeviceTest(
    [string]$BackupPath = "",
    [string[]]$TargetPackages = @(),
    $AccessibilitySettings = $null,
    [string]$PackageName = "neth.iecal.curbox.debug"
) {
    try {
        Set-DeviceAwake $false
    } catch {
        Write-Host "[WARN] Could not restore the device wake state: $($_.Exception.Message)" -ForegroundColor Yellow
    }

    $hasSettingsBackup = $false
    if (-not [string]::IsNullOrWhiteSpace($BackupPath) -and (Test-Path -LiteralPath $BackupPath)) {
        $resolvedBackupPath = [System.IO.Path]::GetFullPath($BackupPath)
        $hasSettingsBackup = ($script:DeviceTestSettingsBackupPath -eq $resolvedBackupPath)
    }

    $settingsRestoreError = $null
    if ($hasSettingsBackup) {
        try {
            Clear-TestAppRules -PackageName $PackageName | Out-Null
        } catch {
            Write-Host "[WARN] Could not clear test rule overrides before restore: $($_.Exception.Message)" -ForegroundColor Yellow
        }

        try {
            Start-Sleep -Milliseconds 500
            Restore-DeviceSettings -BackupPath $BackupPath -PackageName $PackageName | Out-Null
        } catch {
            # Remembered and thrown after the remaining cleanup, so the script fails instead of leaving stale live settings unnoticed.
            $settingsRestoreError = $_.Exception.Message
            Write-Host "[WARN] Could not restore settings backup: $settingsRestoreError" -ForegroundColor Yellow
        }
    } else {
        Write-Host "[WARN] No current-run settings backup exists; skipped test override cleanup to preserve current grants and skips." -ForegroundColor Yellow
    }

    if ($AccessibilitySettings) {
        try {
            Restore-DeviceAccessibilitySettings -AccessibilitySettings $AccessibilitySettings
        } catch {
            Write-Host "[WARN] Could not restore accessibility settings: $($_.Exception.Message)" -ForegroundColor Yellow
        }
    }

    foreach ($targetPackage in $TargetPackages) {
        if ([string]::IsNullOrWhiteSpace($targetPackage)) { continue }
        try {
            Invoke-TestDeviceShell -Command "am force-stop $targetPackage"
        } catch {
            Write-Host "[WARN] Could not stop target app ${targetPackage}: $($_.Exception.Message)" -ForegroundColor Yellow
        }
    }
    try {
        Invoke-TestDeviceShell -Command "input keyevent 3"
    } catch {
        Write-Host "[WARN] Could not return the device to Home: $($_.Exception.Message)" -ForegroundColor Yellow
    }
    if ($settingsRestoreError) {
        throw "Settings restore failed: $settingsRestoreError"
    }
}

function Set-DeviceAwake([bool]$Awake = $true) {
    $val = if ($Awake) { "true" } else { "false" }
    Invoke-TestDeviceShell -Command "svc power stayon $val"
    if ($Awake) {
        $screenState = Get-TestDeviceShellOutput -Command "dumpsys display | grep -i mScreenState"
        if ($screenState -match "OFF") {
            Invoke-TestDeviceShell -Command "input keyevent 26" # POWER
            Start-Sleep -Milliseconds 500
        }
        Invoke-TestDeviceShell -Command "input keyevent 224" # WAKEUP
        Invoke-TestDeviceShell -Command "wm dismiss-keyguard"
        Invoke-TestDeviceShell -Command "input keyevent 82" # UNLOCK / MENU
        Start-Sleep -Milliseconds 500
    }
}

# mWakefulness from `dumpsys power` (Awake, Dozing, Asleep, ...), or $null when the line is missing.
function Get-DeviceWakefulness {
    $dump = Get-TestDeviceShellOutput -Command "dumpsys power | grep 'mWakefulness='"
    if ($dump -notmatch '\bmWakefulness=(\w+)') { return $null }
    return $Matches[1]
}

# Every state but Awake counts as off. An unreadable state is not proof that the screen is off.
function Test-DeviceScreenOff([string]$Wakefulness) {
    return (-not [string]::IsNullOrEmpty($Wakefulness)) -and ($Wakefulness -ne "Awake")
}

<#
.SYNOPSIS
    Checks that a daily limit did not count the time the screen was off.
.DESCRIPTION
    All times are device epoch milliseconds. ScreenOffMs and ScreenOnMs must bound an
    interval in which the screen was off the whole time. The block must come at least
    the allowance (with 5 seconds of margin) plus that interval after LaunchMs, the time
    the app was seen in front.
    Fails when a time is missing or out of order, or the screen was off for less than
    RequiredOffSeconds (1 second of clock slack), so a lost measurement cannot lower
    the bound. Returns Success, Reason, ElapsedSeconds, ScreenOffSeconds, MinSeconds.
#>
function Get-LimitBlockTimeCheck(
    [long]$LaunchMs,
    [long]$ScreenOffMs,
    [long]$ScreenOnMs,
    [long]$BlockedMs,
    [int]$AllowedMinutes,
    [int]$RequiredOffSeconds
) {
    $result = [pscustomobject]@{ Success = $false; Reason = ""; ElapsedSeconds = 0.0; ScreenOffSeconds = 0.0; MinSeconds = 0.0 }
    if ($LaunchMs -le 0 -or $ScreenOffMs -le $LaunchMs -or $ScreenOnMs -le $ScreenOffMs -or $BlockedMs -le $LaunchMs) {
        $result.Reason = "A device time is missing or out of order (launch=$LaunchMs, off=$ScreenOffMs, on=$ScreenOnMs, blocked=$BlockedMs)."
        return $result
    }
    $result.ElapsedSeconds = ($BlockedMs - $LaunchMs) / 1000.0
    $result.ScreenOffSeconds = ($ScreenOnMs - $ScreenOffMs) / 1000.0
    $result.MinSeconds = [math]::Max(5, ($AllowedMinutes * 60) - 5) + $result.ScreenOffSeconds
    if ($RequiredOffSeconds -le 0 -or $result.ScreenOffSeconds -lt ($RequiredOffSeconds - 1)) {
        $result.Reason = "The screen was off for $($result.ScreenOffSeconds)s, less than the required ${RequiredOffSeconds}s."
    } elseif ($result.ElapsedSeconds -lt $result.MinSeconds) {
        $result.Reason = "Blocked $($result.ElapsedSeconds)s after the app was in front, before the $($result.MinSeconds)s lower bound. Screen off time or stale usage was counted."
    } else {
        $result.Success = $true
    }
    return $result
}

function Push-TempStringToDevice([string]$Content, [string]$RemotePath) {
    if ($script:DeviceTestTempStringPushHandler -is [scriptblock]) {
        & $script:DeviceTestTempStringPushHandler $Content $RemotePath | Out-Null
        return
    }
    $tempLocal = [System.IO.Path]::GetTempFileName()
    $utf8NoBom = [System.Text.UTF8Encoding]::new($false)
    [System.IO.File]::WriteAllText($tempLocal, $Content, $utf8NoBom)
    adb push $tempLocal $RemotePath | Out-Null
    Remove-Item $tempLocal -Force -ErrorAction SilentlyContinue
}

function Get-DeviceSettings([string]$PackageName = "neth.iecal.curbox.debug", [switch]$AsObject) {
    if ($script:DeviceTestSettingsReader -is [scriptblock]) {
        return (& $script:DeviceTestSettingsReader $PackageName ([bool]$AsObject))
    }
    # settings.json is UTF-8. PowerShell 5.1 would decode adb output with the console code page.
    $consoleEncoding = [Console]::OutputEncoding
    try {
        [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
        $rawSettings = (adb shell "run-as $PackageName cat files/datastore/settings.json" | Out-String).Trim().Trim([char]65279)
    } finally {
        [Console]::OutputEncoding = $consoleEncoding
    }
    if (-not $rawSettings -or $rawSettings -notmatch "\{") {
        return $null
    }
    if ($AsObject) {
        return ($rawSettings | ConvertFrom-Json)
    }
    return $rawSettings
}

function Backup-DeviceSettings([string]$DestinationPath, [string]$PackageName = "neth.iecal.curbox.debug") {
    $script:DeviceTestSettingsBackupPath = $null
    if (Test-Path -LiteralPath $DestinationPath) {
        Remove-Item -LiteralPath $DestinationPath -Force
    }
    $rawSettings = Get-DeviceSettings -PackageName $PackageName
    if (-not $rawSettings) {
        Write-Error "Failed to read settings.json from device!"
        return $null
    }
    $utf8NoBom = [System.Text.UTF8Encoding]::new($false)
    [System.IO.File]::WriteAllText($DestinationPath, $rawSettings, $utf8NoBom)
    $script:DeviceTestSettingsBackupPath = [System.IO.Path]::GetFullPath($DestinationPath)
    return $rawSettings
}

# Debug-only seam (TestSettingsPatchReceiver). DataStore only bumps its multi-process version
# inside its own writes, so a cp of settings.json is invisible to live processes. The receiver
# applies top-level Settings fields through the app's DataStore, which makes every process re-read.
# A stopped package suppresses the broadcast and reports result=0, so anything but -1 throws.
function Set-DeviceSettingsFields(
    [Parameter(ParameterSetName = 'Fields', Mandatory = $true)]$Fields,
    [Parameter(ParameterSetName = 'Json', Mandatory = $true)][string]$Json,
    [string]$PackageName = "neth.iecal.curbox.debug"
) {
    if ($PSCmdlet.ParameterSetName -eq 'Fields') {
        $Json = ConvertTo-Json -InputObject $Fields -Depth 25 -Compress
    }
    Push-TempStringToDevice -Content $Json -RemotePath "/data/local/tmp/test_settings_patch.json" | Out-Null
    Invoke-TestDeviceShell -Command "run-as $PackageName cp /data/local/tmp/test_settings_patch.json files/test_settings_patch.json"
    Invoke-TestDeviceShell -Command "rm -f /data/local/tmp/test_settings_patch.json"
    $output = Get-TestDeviceShellOutput -Command "am broadcast -a neth.iecal.curbox.debug.action.APPLY_TEST_SETTINGS_PATCH -p $PackageName"
    if ($output -notmatch 'Broadcast completed: result=(-?\d+)') {
        throw "Settings patch broadcast gave no result: $output"
    }
    if ([int]$Matches[1] -ne -1) {
        throw "Settings patch was not applied (result=$($Matches[1])): $output"
    }
}

function Restore-DeviceSettings([string]$BackupPath, [string]$PackageName = "neth.iecal.curbox.debug") {
    if (-not (Test-Path $BackupPath)) {
        Write-Error "Backup file not found at: $BackupPath"
        return $false
    }
    # Patch first so live processes reload the baseline; the cp below still runs so the file bytes equal the backup.
    $patchError = $null
    try {
        # A stopped package (after force-stop) drops every broadcast, so the patch receiver never runs.
        if ((Get-TestDeviceShellOutput -Command "dumpsys package $PackageName") -match 'User 0:[^\r\n]*stopped=true') {
            Start-TestApp -PackageName $PackageName -ActivityName "neth.iecal.curbox.ui.activity.FragmentActivity"
            Invoke-TestDeviceShell -Command "input keyevent 3"
        }
        Set-DeviceSettingsFields -Json ([System.IO.File]::ReadAllText($BackupPath)) -PackageName $PackageName
    } catch {
        $patchError = $_.Exception.Message
    }
    Push-TestDeviceFile -LocalPath $BackupPath -RemotePath "/data/local/tmp/settings_backup.json"
    Invoke-TestDeviceShell -Command "run-as $PackageName cp /data/local/tmp/settings_backup.json files/datastore/settings.json"
    Invoke-TestDeviceShell -Command "run-as $PackageName chmod 660 files/datastore/settings.json"
    Invoke-TestDeviceShell -Command "rm -f /data/local/tmp/settings_backup.json"
    Invoke-TestDeviceShell -Command "am broadcast -a neth.iecal.curbox.refresh.app_rules -p $PackageName"
    if ($patchError) {
        throw "Live settings restore through the patch seam failed (backup file was still restored): $patchError"
    }
    return $true
}

function Set-DeviceAppRuleSnapshot($AppRuleSnapshot, [string]$PackageName = "neth.iecal.curbox.debug") {
    # Raw replace on purpose: updateAppRuleSnapshot would apply the change delay gate and guardian revocations.
    Set-DeviceSettingsFields -Fields @{ appRuleSnapshot = $AppRuleSnapshot } -PackageName $PackageName
    Invoke-TestDeviceShell -Command "am broadcast -a neth.iecal.curbox.refresh.app_rules -p $PackageName"
    Start-Sleep -Seconds 1
    return $true
}

function Set-DeviceUsageGeneration([long]$GenerationStartedAtMs = 0, [string]$PackageName = "neth.iecal.curbox.debug") {
    if ($GenerationStartedAtMs -le 0) {
        $GenerationStartedAtMs = [System.DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    }
    Set-DeviceSettingsFields -Fields @{ useDayGenerationStartedAtMs = $GenerationStartedAtMs } -PackageName $PackageName
    Invoke-TestDeviceShell -Command "am broadcast -a neth.iecal.curbox.refresh.app_rules -p $PackageName"
    Start-Sleep -Seconds 1
    return $GenerationStartedAtMs
}

<#
.SYNOPSIS
    Lists how the stored app rule snapshot differs from the injected one.
.DESCRIPTION
    Every injected property of every group and rule must be stored with the same value,
    and no other group or rule may remain. Array order is ignored. membershipHistory is
    not compared because the app rewrites it when a group's apps change.
#>
function Get-AppRuleSnapshotMismatch($Expected, $Actual) {
    foreach ($kind in 'appGroups', 'appRules') {
        $wanted = @($Expected.$kind | Where-Object { $null -ne $_ })
        $stored = @($Actual.$kind | Where-Object { $null -ne $_ })
        $wantedIds = @($wanted | ForEach-Object { $_.id } | Sort-Object) -join ','
        $storedIds = @($stored | ForEach-Object { $_.id } | Sort-Object) -join ','
        if ($wantedIds -cne $storedIds) {
            "$kind ids: injected [$wantedIds], stored [$storedIds]"
            continue
        }
        foreach ($item in $wanted) {
            $match = $stored | Where-Object { $_.id -ceq $item.id }
            foreach ($property in $item.PSObject.Properties) {
                # The app drops properties its model does not have.
                if ($property.Name -eq 'membershipHistory' -or -not $match.PSObject.Properties[$property.Name]) { continue }
                $want = ConvertTo-CanonicalJsonText $property.Value
                $got = ConvertTo-CanonicalJsonText $match.($property.Name)
                if ($want -cne $got) { "$kind $($item.id).$($property.Name): injected $want, stored $got" }
            }
        }
    }
}

# Text form of a parsed JSON value that ignores property order, array order, and null properties.
function ConvertTo-CanonicalJsonText($Value) {
    if ($null -eq $Value) { return 'null' }
    if ($Value -is [System.Management.Automation.PSCustomObject]) {
        $fields = @($Value.PSObject.Properties | Where-Object { $null -ne $_.Value } | Sort-Object Name |
            ForEach-Object { "$($_.Name):$(ConvertTo-CanonicalJsonText $_.Value)" })
        return "{$($fields -join ',')}"
    }
    if ($Value -is [System.Array]) {
        $items = @($Value | ForEach-Object { ConvertTo-CanonicalJsonText $_ } | Sort-Object)
        return "[$($items -join ',')]"
    }
    return "$Value"
}

<#
.SYNOPSIS
    Applies an app rule snapshot through the debug BootReceiver and checks that it was stored.
.DESCRIPTION
    Throws when settings.json does not hold the injected rules within ApplyTimeoutSeconds,
    for example when the app rejects the snapshot or delays it behind the change gate.
    It does not check that the accessibility service already uses them.
#>
function Inject-TestAppRules(
    $AppRuleSnapshot,
    [string]$PackageName = "neth.iecal.curbox.debug",
    [long]$UsageGenerationStartedAtMs = 0,
    $AppRuleRolloverState = $null,
    [switch]$PreserveOverrides,
    [int]$ApplyTimeoutSeconds = 5
) {
    if (-not $PreserveOverrides) {
        Invoke-TestDeviceShell -Command "am broadcast -a neth.iecal.curbox.action.CLEAR_TEST_APP_RULE_OVERRIDES -p $PackageName"
        Start-Sleep -Milliseconds 500
    }

    # One patch for both fields so the service sees a single settings emission before the snapshot.
    # The snapshot itself stays on the BootReceiver seam: it applies the same normalization, change
    # delay gate, and guardian revocations as the app, which a raw field patch would skip.
    $preFields = @{}
    if ($UsageGenerationStartedAtMs -gt 0) { $preFields.useDayGenerationStartedAtMs = $UsageGenerationStartedAtMs }
    if ($AppRuleRolloverState) { $preFields.appRuleRolloverState = $AppRuleRolloverState }
    if ($preFields.Count -gt 0) {
        Set-DeviceSettingsFields -Fields $preFields -PackageName $PackageName
    }

    $rulesSnapshotJson = if ($AppRuleSnapshot -is [string]) {
        $AppRuleSnapshot
    } else {
        ($AppRuleSnapshot | ConvertTo-Json -Depth 20 -Compress)
    }

    Push-TempStringToDevice -Content $rulesSnapshotJson -RemotePath "/data/local/tmp/app_rules_inject.json"

    $shScript = "CONTENT=`$(cat /data/local/tmp/app_rules_inject.json)`nam broadcast -a neth.iecal.curbox.action.APPLY_TEST_APP_RULES -p $PackageName --es extra_app_rules_json `"`$CONTENT`"`n"
    Push-TempStringToDevice -Content $shScript -RemotePath "/data/local/tmp/inject.sh"

    Invoke-TestDeviceShell -Command "chmod 755 /data/local/tmp/inject.sh; /data/local/tmp/inject.sh"
    Invoke-TestDeviceShell -Command "rm -f /data/local/tmp/app_rules_inject.json /data/local/tmp/inject.sh"
    Invoke-TestDeviceShell -Command "am broadcast -a neth.iecal.curbox.refresh.app_rules -p $PackageName"
    Start-Sleep -Seconds 1

    # The broadcast has no result, so read the settings back.
    $expected = $rulesSnapshotJson | ConvertFrom-Json
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    do {
        $settings = Get-DeviceSettings -PackageName $PackageName -AsObject
        $mismatch = @(Get-AppRuleSnapshotMismatch -Expected $expected -Actual $settings.appRuleSnapshot)
        if ($mismatch.Count -eq 0) { return }
        Start-Sleep -Milliseconds 250
    } while ($watch.Elapsed.TotalSeconds -lt $ApplyTimeoutSeconds)
    throw "Test app rules were not applied: $($mismatch -join '; ')"
}

function Clear-TestAppRules([string]$PackageName = "neth.iecal.curbox.debug") {
    Invoke-TestDeviceShell -Command "am broadcast -a neth.iecal.curbox.action.CLEAR_TEST_APP_RULE_OVERRIDES -p $PackageName"
    Invoke-TestDeviceShell -Command "am broadcast -a neth.iecal.curbox.refresh.app_rules -p $PackageName"
}

function Dump-UI([int]$MaxRetries = 3) {
    for ($i = 1; $i -le $MaxRetries; $i++) {
        adb shell "rm -f /sdcard/curbox_dump.xml" | Out-Null
        $dumpResult = adb shell "uiautomator dump /sdcard/curbox_dump.xml" | Out-String
        if ($dumpResult -match "ERROR: could not get idle state" -or $dumpResult -match "ERROR:") {
            Start-Sleep -Milliseconds 500
            continue
        }
        $content = adb shell "cat /sdcard/curbox_dump.xml" | Out-String
        if ($content -and $content -match "<\?xml") {
            return $content
        }
        Start-Sleep -Milliseconds 300
    }
    # Final attempt fallback
    return (adb shell "cat /sdcard/curbox_dump.xml" | Out-String)
}

function Wait-For-UI([string]$Pattern, [int]$TimeoutSeconds = 8) {
    if ($script:DeviceTestUiWaitHandler -is [scriptblock]) {
        return (& $script:DeviceTestUiWaitHandler $Pattern $TimeoutSeconds)
    }
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $lastUi = ""
    while ($sw.Elapsed.TotalSeconds -lt $TimeoutSeconds) {
        $lastUi = Dump-UI
        if ($lastUi -match $Pattern) {
            return $lastUi
        }
        Start-Sleep -Milliseconds 500
    }
    return $lastUi
}

function Get-NodeBounds([string]$Xml, [string]$Pattern) {
    # Attempt structured XML XPath query if pattern matches attribute
    if ($Pattern -match '^([a-zA-Z0-9_\-]+)="([^"]+)"$') {
        $attrName = $matches[1]
        $attrValue = $matches[2]
        try {
            [xml]$doc = $Xml
            $node = $doc.SelectSingleNode("//node[@$attrName='$attrValue']")
            if ($node -and $node.bounds -match '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') {
                $x1 = [int]$matches[1]; $y1 = [int]$matches[2]; $x2 = [int]$matches[3]; $y2 = [int]$matches[4]
                $cx = [int](($x1 + $x2) / 2); $cy = [int](($y1 + $y2) / 2)
                return @{ Found = $true; X = $cx; Y = $cy; X1 = $x1; Y1 = $y1; X2 = $x2; Y2 = $y2 }
            }
        } catch {
            # Fall back to regex on XML parse error
        }
    }

    # Regex fallback
    if ($Xml -match "$Pattern[^>]*bounds=`"\[(\d+),(\d+)\]\[(\d+),(\d+)\]`"") {
        $x1 = [int]$matches[1]; $y1 = [int]$matches[2]; $x2 = [int]$matches[3]; $y2 = [int]$matches[4]
        $cx = [int](($x1 + $x2) / 2); $cy = [int](($y1 + $y2) / 2)
        return @{ Found = $true; X = $cx; Y = $cy; X1 = $x1; Y1 = $y1; X2 = $x2; Y2 = $y2 }
    }
    return @{ Found = $false }
}

# The icons have no resource ID, and their names follow the device language.
function Get-ContributorAppIcons([string]$Xml, [string]$PackageName = "neth.iecal.curbox.debug") {
    try { $doc = [xml]$Xml } catch { return }
    $area = "//node[@resource-id='${PackageName}:id/approval_contributor_app_groups']"
    foreach ($node in $doc.SelectNodes("$area//node[@class='android.widget.ImageView']")) {
        if ($node.bounds -notmatch '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') { continue }
        [pscustomobject]@{
            Label = $node.'content-desc'
            X = [int](([int]$matches[1] + [int]$matches[3]) / 2)
            Y = [int](([int]$matches[2] + [int]$matches[4]) / 2)
        }
    }
}

function Tap-Node([string]$Xml, [string]$Pattern, [string]$Label = "", [switch]$Optional) {
    $node = Get-NodeBounds $Xml $Pattern
    if ($node.Found) {
        adb shell "input tap $($node.X) $($node.Y)"
        if ($Label) {
            Write-Host "Tapped $Label at ($($node.X), $($node.Y))" -ForegroundColor DarkGray
        }
        return $true
    }
    if (-not $Optional -and $Label) {
        Write-Host "[FAIL] Could not find node: $Label" -ForegroundColor Red
    }
    return $false
}

function Tap-TestRulePicker([string]$Xml, [int]$EndIconInsetPixels = 48) {
    $picker = Get-NodeBounds $Xml 'resource-id="neth.iecal.curbox.debug:id/rule_picker"'
    if (-not $picker.Found) {
        return $false
    }

    $inset = [Math]::Max(1, $EndIconInsetPixels)
    $tapX = [Math]::Max($picker.X1, $picker.X2 - $inset)
    Write-Host "[DIAGNOSTIC] Rule picker tap at ($tapX, $($picker.Y)); bounds=[$($picker.X1),$($picker.Y1)][$($picker.X2),$($picker.Y2)]." -ForegroundColor DarkGray
    Invoke-TestDeviceShell -Command "input tap $tapX $($picker.Y)"
    return $true
}

function Get-TestRulePickerLabel([string]$Xml) {
    try {
        [xml]$doc = $Xml
        $node = $doc.SelectSingleNode("//node[@resource-id='neth.iecal.curbox.debug:id/rule_picker']")
        if ($node) {
            return $node.GetAttribute("text").Trim()
        }
    } catch {
        return ""
    }
    return ""
}

function Get-TestRulePickerPopupBounds([string]$WindowDump) {
    if ([string]::IsNullOrWhiteSpace($WindowDump)) {
        return [PSCustomObject]@{ Found = $false }
    }

    $lines = $WindowDump -split "`r?`n"
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -notmatch '^\s*Window #\d+ Window\{[^}]*PopupWindow:') {
            continue
        }

        $blockLines = @($lines[$i])
        for ($j = $i + 1; $j -lt $lines.Count -and $lines[$j] -notmatch '^\s*Window #\d+ Window\{'; $j++) {
            $blockLines += $lines[$j]
        }
        $block = $blockLines -join "`n"
        if ($block -notmatch 'mParentWindow=.*neth\.iecal\.curbox\.debug/' -or
            $block -notmatch 'mHasSurface=true' -or
            $block -notmatch 'isVisible=true') {
            continue
        }

        $frameLine = @($blockLines | Where-Object { $_ -match '^\s*Frames:' } | Select-Object -First 1)
        if ($frameLine -and $frameLine[0] -match 'frame=\[(\d+),(\d+)\]\[(\d+),(\d+)\]') {
            $x1 = [int]$matches[1]
            $y1 = [int]$matches[2]
            $x2 = [int]$matches[3]
            $y2 = [int]$matches[4]
            if ($x2 -gt $x1 -and $y2 -gt $y1) {
                return [PSCustomObject]@{
                    Found = $true
                    X1 = $x1
                    Y1 = $y1
                    X2 = $x2
                    Y2 = $y2
                    Width = $x2 - $x1
                    Height = $y2 - $y1
                }
            }
        }
    }
    return [PSCustomObject]@{ Found = $false }
}

function Get-TestRulePickerRowTapPoint($PopupBounds, [int]$CandidateIndex, [int]$CandidateCount) {
    if (-not $PopupBounds -or -not $PopupBounds.Found -or
        $CandidateCount -lt 1 -or $CandidateIndex -lt 0 -or $CandidateIndex -ge $CandidateCount -or
        $PopupBounds.Width -le 0 -or $PopupBounds.Height -lt $CandidateCount) {
        return [PSCustomObject]@{ Found = $false }
    }

    $rowHeight = [double]$PopupBounds.Height / $CandidateCount
    return [PSCustomObject]@{
        Found = $true
        X = [int][Math]::Floor($PopupBounds.X1 + ($PopupBounds.Width / 2.0))
        Y = [int][Math]::Floor($PopupBounds.Y1 + (($CandidateIndex + 0.5) * $rowHeight))
    }
}

function Wait-ForTestRulePickerPopup([int]$TimeoutSeconds = 10) {
    $stopwatch = [System.Diagnostics.Stopwatch]::StartNew()
    $lastWindowDump = ""
    do {
        $lastWindowDump = Get-TestDeviceShellOutput -Command "dumpsys window windows"
        $bounds = Get-TestRulePickerPopupBounds -WindowDump $lastWindowDump
        if ($bounds.Found) {
            return $bounds
        }
        Start-Sleep -Milliseconds 200
    } while ($stopwatch.Elapsed.TotalSeconds -lt $TimeoutSeconds)
    $windowLines = $lastWindowDump -split "`r?`n"
    $popupHeaders = @(for ($i = 0; $i -lt $windowLines.Count; $i++) { if ($windowLines[$i] -match 'Window #\d+ Window\{[^}]*PopupWindow:') { $i } })
    $windowSummary = @($windowLines | Where-Object { $_ -match 'PopupWindow|mParentWindow|mHasSurface|Frames:|isVisible|mCurrentFocus' } | Select-Object -Last 24)
    if ($windowSummary.Count -gt 0) {
        Write-Host "[DIAGNOSTIC] Could not locate the visible picker popup in WindowManager: $($windowSummary -join ' | ')" -ForegroundColor DarkYellow
    }
    foreach ($headerIndex in $popupHeaders) {
        $popupBlock = @($windowLines[$headerIndex..([Math]::Min($windowLines.Count - 1, $headerIndex + 35))])
        $popupInfo = @($popupBlock | Where-Object { $_ -match 'Window #|mAttrs|mParentWindow|mHasSurface|Frames:|isVisible' })
        Write-Host "[DIAGNOSTIC] Popup window state: $($popupInfo -join ' | ')" -ForegroundColor DarkYellow
    }
    return [PSCustomObject]@{ Found = $false }
}

function Tap-TestRulePickerRow([int]$CandidateIndex, [int]$CandidateCount) {
    $popupBounds = Wait-ForTestRulePickerPopup
    $tapPoint = Get-TestRulePickerRowTapPoint -PopupBounds $popupBounds -CandidateIndex $CandidateIndex -CandidateCount $CandidateCount
    if (-not $tapPoint.Found) {
        return $false
    }
    Write-Host "Tapped rule picker row $CandidateIndex at ($($tapPoint.X), $($tapPoint.Y)) from visible popup bounds [$($popupBounds.X1),$($popupBounds.Y1)][$($popupBounds.X2),$($popupBounds.Y2)]." -ForegroundColor DarkGray
    Invoke-TestDeviceShell -Command "input tap $($tapPoint.X) $($tapPoint.Y)"
    Start-Sleep -Milliseconds 250
    return $true
}

function Get-TestRulePickerOptions([string]$CurrentUi, [int]$CandidateCount) {
    if ($CandidateCount -lt 1) {
        return [PSCustomObject]@{ Success = $false; Options = @(); Ui = $CurrentUi }
    }

    $options = @()
    $ui = $CurrentUi
    for ($index = 0; $index -lt $CandidateCount; $index++) {
        if (-not (Tap-TestRulePicker -Xml $ui)) {
            return [PSCustomObject]@{ Success = $false; Options = @($options); Ui = $ui }
        }
        if (-not (Tap-TestRulePickerRow -CandidateIndex $index -CandidateCount $CandidateCount)) {
            return [PSCustomObject]@{ Success = $false; Options = @($options); Ui = $ui }
        }
        $ui = Wait-For-UI -Pattern 'resource-id="neth\.iecal\.curbox\.debug:id/rule_picker"' -TimeoutSeconds 3
        $label = Get-TestRulePickerLabel -Xml $ui
        if ([string]::IsNullOrWhiteSpace($label)) {
            return [PSCustomObject]@{ Success = $false; Options = @($options); Ui = $ui }
        }
        $options += [PSCustomObject]@{ Index = $index; Label = $label }
    }

    $uniqueLabels = @($options | ForEach-Object { $_.Label } | Select-Object -Unique)
    return [PSCustomObject]@{
        Success = ($options.Count -eq $CandidateCount -and $uniqueLabels.Count -eq $CandidateCount)
        Options = @($options)
        Ui = $ui
    }
}

function Get-TestGrantInputState([string]$Xml) {
    $fields = @()
    try { [xml]$doc = $Xml } catch { $doc = $null }
    foreach ($name in @('additional_minutes_input', 'total_minutes_input')) {
        $node = if ($doc) { $doc.SelectSingleNode("//node[@resource-id='neth.iecal.curbox.debug:id/$name']") } else { $null }
        $value = if ($node) { $node.GetAttribute('text') } else { '' }
        $kind = if (-not $node) { 'missing' } elseif ($value -eq '') { 'empty' } elseif ($value -match '\d') { 'numeric content' } else { 'nonnumeric hint' }
        $fields += [PSCustomObject]@{ Name = $name; Kind = $kind }
    }
    return [PSCustomObject]@{
        Reset = (@($fields | Where-Object { $_.Kind -notin @('empty', 'nonnumeric hint') }).Count -eq 0)
        Fields = $fields
    }
}

function Select-TestRulePickerOption([string]$CurrentUi, $CandidateOptions, [string]$RuleName) {
    $options = @($CandidateOptions)
    $matches = @($options | Where-Object { $_.Label -eq $RuleName })
    if ($matches.Count -ne 1) {
        return [PSCustomObject]@{ Success = $false; Label = (Get-TestRulePickerLabel -Xml $CurrentUi); Ui = $CurrentUi }
    }

    $currentLabel = Get-TestRulePickerLabel -Xml $CurrentUi
    if ($currentLabel -eq $RuleName) {
        return [PSCustomObject]@{ Success = $true; Label = $currentLabel; Ui = $CurrentUi }
    }

    if (-not (Tap-TestRulePicker -Xml $CurrentUi) -or
        -not (Tap-TestRulePickerRow -CandidateIndex ([int]$matches[0].Index) -CandidateCount $options.Count)) {
        return [PSCustomObject]@{ Success = $false; Label = $currentLabel; Ui = $CurrentUi }
    }

    $ui = Wait-For-UI -Pattern 'resource-id="neth\.iecal\.curbox\.debug:id/rule_picker"' -TimeoutSeconds 3
    $selectedLabel = Get-TestRulePickerLabel -Xml $ui
    return [PSCustomObject]@{
        Success = ($selectedLabel -eq $RuleName)
        Label = $selectedLabel
        Ui = $ui
    }
}

function Assert-WindowFocus([string]$ExpectedActivity, [switch]$PassThru) {
    $windowFocus = Get-TestDeviceShellOutput -Command "dumpsys window displays | grep -E 'mCurrentFocus|mFocusedApp'"
    if (-not $windowFocus -or $windowFocus.Trim() -eq "") {
        $windowFocus = Get-TestDeviceShellOutput -Command "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'"
    }
    $isMatch = $windowFocus -match $ExpectedActivity
    if (-not $isMatch -and -not $PassThru) {
        Write-Error "Window focus mismatch! Expected '$ExpectedActivity' but observed: $($windowFocus.Trim())"
    }
    if ($PassThru) {
        return @{
            Success = $isMatch
            RawFocus = $windowFocus.Trim()
        }
    }
    return $isMatch
}

function Wait-ForWindowFocus(
    [string]$ExpectedActivity,
    [int]$TimeoutSeconds = 5,
    [int]$PollIntervalMilliseconds = 200
) {
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    $focus = Assert-WindowFocus -ExpectedActivity $ExpectedActivity -PassThru
    while (-not $focus.Success -and $watch.Elapsed.TotalSeconds -lt $TimeoutSeconds) {
        Start-Sleep -Milliseconds $PollIntervalMilliseconds
        $focus = Assert-WindowFocus -ExpectedActivity $ExpectedActivity -PassThru
    }
    return $focus
}


# Denial flow (overlay ticket 13): an app rule denial covers the app with the block
# overlay, sends Home, and about 300ms later starts GuardianApprovalActivity. The
# denied app is already in the background when the guardian screen is in front.

<#
.SYNOPSIS
    Summarizes denial flows from ActivityTaskManager START lines (logcat -v epoch).
.DESCRIPTION
    A flow is: [target app START], Home START, then GuardianApprovalActivity START.
    A target app START resets the Home seen so far, so a Home sent by the harness or
    by BACK before the launch does not count. A guardian START without a Home after
    the last target START, including a second guardian START in one flow, is a
    violation. Only lines newer than SinceMs are read.
    HomeToGuardianGapsMs holds the Home to guardian START gap of each flow.
#>
function Get-DenialFlowSummary([string]$LogcatText, [string]$TargetPackage, [long]$SinceMs = 0) {
    $homeStarts = 0; $guardianStarts = 0; $targetStarts = 0; $flows = 0; $violations = 0
    $gaps = New-Object System.Collections.Generic.List[long]
    $homeSeen = $false
    $lastHomeMs = 0
    foreach ($line in ($LogcatText -split "`r?`n")) {
        $time = [regex]::Match($line, '^\s*(?<s>\d+)\.(?<ms>\d{3})\s')
        if (-not $time.Success -or $line -notmatch 'START u0 ') { continue }
        $timeMs = ([long]$time.Groups['s'].Value * 1000) + [long]$time.Groups['ms'].Value
        if ($timeMs -le $SinceMs) { continue }
        if ($line -match 'GuardianApprovalActivity') {
            $guardianStarts++
            if ($homeSeen) {
                $flows++
                $gaps.Add($timeMs - $lastHomeMs)
            } else {
                $violations++
            }
            $homeSeen = $false
        } elseif ($line -match 'category\.HOME') {
            $homeStarts++
            $homeSeen = $true
            $lastHomeMs = $timeMs
        } elseif ($TargetPackage -and $line -match ('cmp=' + [regex]::Escape($TargetPackage) + '/')) {
            $targetStarts++
            $homeSeen = $false
        }
    }
    return [pscustomobject]@{
        Flows = $flows
        GuardianStartCount = $guardianStarts
        HomeStartCount = $homeStarts
        TargetStartCount = $targetStarts
        Violations = $violations
        HomeToGuardianGapsMs = @($gaps)
    }
}

<#
.SYNOPSIS
    Counts block overlay windows in a `dumpsys window` text.
.DESCRIPTION
    The overlay is a TYPE_ACCESSIBILITY_OVERLAY window with no task. Some devices
    print the type name and others print 2032. Any accessibility overlay counts, so
    run it with other accessibility services off or accept that limit.
#>
function Get-BlockOverlayWindowCount([string]$WindowDump) {
    if ([string]::IsNullOrEmpty($WindowDump)) { return 0 }
    return [regex]::Matches($WindowDump, '\bty=(?:ACCESSIBILITY_OVERLAY|2032)\b').Count
}

# Keep the pattern in single quotes: PowerShell 5.1 drops double quotes from adb arguments.
$script:BlockOverlayWindowQuery = "dumpsys window | grep -E 'ty=ACCESSIBILITY_OVERLAY|ty=2032'"

function Get-TestDeviceBlockOverlayCount {
    $dump = Get-TestDeviceShellOutput -Command $script:BlockOverlayWindowQuery
    return Get-BlockOverlayWindowCount -WindowDump $dump
}

<#
.SYNOPSIS
    Launches an app and returns the overlay count of the first device sample that saw one.
.DESCRIPTION
    A denial keeps the overlay up for well under a second, so the sampling loop runs on
    the device in the same shell as the launch. Returns 0 when no sample saw it.
#>
function Start-TestAppSamplingBlockOverlay(
    [string]$PackageName,
    [string]$ActivityName = "",
    [int]$MaxSamples = 100
) {
    $launch = Get-TestAppLaunchCommand -PackageName $PackageName -ActivityName $ActivityName
    $loop = "i=0; while [ `$i -lt $MaxSamples ]; do $script:BlockOverlayWindowQuery && break; i=`$((i+1)); done"
    $dump = Get-TestDeviceShellOutput -Command "$launch >/dev/null 2>&1; $loop"
    return Get-BlockOverlayWindowCount -WindowDump $dump
}

# True when the focused window belongs to the app. mFocusedApp alone does not count:
# it can still name the app while Home or the guardian screen has the window focus.
function Test-TargetAppFocused([string]$RawFocus, [string]$PackageName) {
    return $RawFocus -match "mCurrentFocus=[^\r\n]*\s$([regex]::Escape($PackageName))/"
}

# Guardian screen starts after SinceMs and before BoundaryMs, from ActivityTaskManager lines.
function Get-EarlyGuardianStartCount([string]$LogcatText, [long]$SinceMs, [long]$BoundaryMs) {
    $all = (Get-DenialFlowSummary -LogcatText $LogcatText -TargetPackage "" -SinceMs $SinceMs).GuardianStartCount
    $onTime = (Get-DenialFlowSummary -LogcatText $LogcatText -TargetPackage "" -SinceMs ($BoundaryMs - 1)).GuardianStartCount
    return $all - $onTime
}

# Minutes shown in the grant form's current total field, or $null when the field is absent.
function Get-GuardianCurrentTotalMinutes([string]$Xml) {
    try { [xml]$doc = $Xml } catch { return $null }
    $node = $doc.SelectSingleNode("//node[@resource-id='neth.iecal.curbox.debug:id/current_total']")
    if (-not $node -or $node.GetAttribute('text') -notmatch '\d+') { return $null }
    return [int]$Matches[0]
}

# True when one toast record in a `dumpsys notification` text is from the package and shows the message.
function Test-ToastFromPackage([string]$Text, [string]$PackageName, [string]$Message) {
    $record = "ToastRecord\{[^\r\n]*\d+:$([regex]::Escape($PackageName))/[^\r\n]*text=$([regex]::Escape($Message))"
    return $Text -match $record
}

# Rule names on the newest guardian screen line after SinceMs (`logcat -v epoch -s GuardianApprovalE2E:I`).
function Get-GuardianDenialRuleNames([string]$LogText, [long]$SinceMs = 0) {
    $names = @()
    foreach ($line in ($LogText -split "`r?`n")) {
        if ($line -notmatch '^\s*(\d+)\.(\d{3})\s.*(?:activity_created|screen_reused) .*?denials=(.*?)(?: denial_ids=|\s*$)') { continue }
        if (([long]$Matches[1] * 1000 + [long]$Matches[2]) -le $SinceMs) { continue }
        $names = @($Matches[3] -split '\|')
    }
    return $names
}

function Get-TestDeviceDenialFlowSummary([string]$TargetPackage, [long]$SinceMs = 0) {
    $logcat = Get-TestDeviceShellOutput -Command 'logcat -b system -d -v epoch -s ActivityTaskManager:I'
    return Get-DenialFlowSummary -LogcatText $logcat -TargetPackage $TargetPackage -SinceMs $SinceMs
}

<#
.SYNOPSIS
    Waits until a denial flow after SinceMs finished and the guardian screen has focus.
.DESCRIPTION
    Focus alone can pass on a guardian screen left over from an earlier step, so the
    wait also needs the START order from logcat. A guardian screen that opened without
    Home after SinceMs (Summary.Violations) fails the wait. Take SinceMs with
    Get-TestDeviceEpochTimeMs before launching the denied app.
    Returns Success, Summary, Focus, and ElapsedSeconds.
#>
function Wait-ForDenialFlow(
    [string]$TargetPackage,
    [long]$SinceMs,
    [int]$TimeoutSeconds = 10,
    [int]$PollIntervalMilliseconds = 250,
    [int]$ExpectedFlows = 1
) {
    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    do {
        $summary = Get-TestDeviceDenialFlowSummary -TargetPackage $TargetPackage -SinceMs $SinceMs
        $focus = Assert-WindowFocus -ExpectedActivity "GuardianApprovalActivity" -PassThru
        $success = ($summary.Flows -ge $ExpectedFlows) -and ($summary.Violations -eq 0) -and $focus.Success
        if (-not $success) { Start-Sleep -Milliseconds $PollIntervalMilliseconds }
    } while (-not $success -and $watch.Elapsed.TotalSeconds -lt $TimeoutSeconds)
    return [pscustomobject]@{
        Success = $success
        Summary = $summary
        Focus = $focus
        ElapsedSeconds = [math]::Round($watch.Elapsed.TotalSeconds, 1)
    }
}

function New-GuardianPinAuthConfig(
    [string]$Pin,
    [byte[]]$SaltBytes = $null,
    [int]$Iterations = 120000,
    [string]$Algorithm = "PBKDF2WithHmacSHA256"
) {
    if (-not $Pin) {
        return [PSCustomObject]@{
            passwordSalt = ""
            passwordVerifier = ""
            kdfAlgorithm = $Algorithm
            kdfIterations = $Iterations
        }
    }

    if (-not $SaltBytes) {
        $SaltBytes = [byte[]]::new(16)
        $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
        $rng.GetBytes($SaltBytes)
    }

    $kdf = [System.Security.Cryptography.Rfc2898DeriveBytes]::new(
        $Pin,
        $SaltBytes,
        $Iterations,
        [System.Security.Cryptography.HashAlgorithmName]::SHA256
    )
    $verifierBytes = $kdf.GetBytes(32)

    return [PSCustomObject]@{
        passwordSalt = [Convert]::ToBase64String($SaltBytes)
        passwordVerifier = [Convert]::ToBase64String($verifierBytes)
        kdfAlgorithm = $Algorithm
        kdfIterations = $Iterations
    }
}

function New-TestAppGroup([string]$GroupId, [string]$GroupName, [string[]]$Packages, [long]$EffectiveFromMs = [long]::MinValue) {
    return [PSCustomObject]@{
        id = $GroupId
        name = $GroupName
        selectedPackages = @($Packages)
        membershipHistory = @(
            [PSCustomObject]@{
                effectiveFromMs = $EffectiveFromMs
                selectedPackages = @($Packages)
            }
        )
    }
}

function New-ContributorAppRuleConfig(
    [string]$TargetPackage,
    [string]$ContributorPackage = "com.initialcoms.ridi",
    [long]$RequiredMinutes = 1,
    [long]$AllowedMinutes = 1440,
    [string]$TargetGroupId = "test-target-group-01",
    [string]$ContributorGroupId = "test-contrib-group-01",
    [string]$RuleId = "test-rule-01",
    [bool]$GuardianExtraTimeAllowed = $true,
    [long]$EffectiveFromMs = [long]::MinValue
) {
    $groupTarget = New-TestAppGroup -GroupId $TargetGroupId -GroupName "테스트 타깃 앱" -Packages @($TargetPackage)
    $groupContrib = New-TestAppGroup -GroupId $ContributorGroupId -GroupName "학습" -Packages @($ContributorPackage) -EffectiveFromMs $EffectiveFromMs

    $rule = [PSCustomObject]@{
        id = $RuleId
        name = "게임 제한"
        isActive = $true
        weekdays = @(0, 1, 2, 3, 4, 5, 6)
        startMinute = 0
        endMinute = 0
        appGroupId = $TargetGroupId
        allowedMinutes = $AllowedMinutes
        usageConditionEnabled = $true
        usageConditionMinutes = $RequiredMinutes
        contributorGroupConditionMinutes = [PSCustomObject]@{
            $ContributorGroupId = $RequiredMinutes
        }
        contributorGroupIds = @($ContributorGroupId)
        earnedAllowanceEnabled = $false
        guardianExtraTimeAllowed = $GuardianExtraTimeAllowed
        timeRanges = @(
            [PSCustomObject]@{
                startMinute = 0
                endMinute = 0
            }
        )
        scope = [PSCustomObject]@{
            includeAllApps = $false
            includedGroupIds = @($TargetGroupId)
            excludedGroupIds = @()
        }
    }

    return [PSCustomObject]@{
        appGroups = @($groupTarget, $groupContrib)
        appRules = @($rule)
    }
}

function New-GuardianExtraTimePickerAppRuleConfig(
    [string]$TargetPackage,
    [string]$OtherPackage,
    [string]$TargetGroupId = "picker-target-group",
    [string]$OtherGroupId = "picker-other-group",
    [string]$NightRuleId = "night-rule",
    [string]$BlockingRuleId = "blocking-rule",
    [string]$UsageRuleId = "usage-rule",
    [string]$FutureRuleId = "future-rule",
    [int]$FutureWindowStartMinute = 480
) {
    if ($FutureWindowStartMinute -lt 0 -or $FutureWindowStartMinute -ge 1440) {
        Write-Error "FutureWindowStartMinute must be between 0 and 1439."
    }

    $targetGroup = New-TestAppGroup -GroupId $TargetGroupId -GroupName "테스트 타깃 앱" -Packages @($TargetPackage)
    $otherGroup = New-TestAppGroup -GroupId $OtherGroupId -GroupName "다른 앱" -Packages @($OtherPackage)

    $sharedRuleValues = @{
        isActive = $true
        weekdays = @(0, 1, 2, 3, 4, 5, 6)
        startMinute = 0
        endMinute = 0
        usageConditionEnabled = $false
        usageConditionMinutes = 0
        contributorGroupConditionMinutes = [PSCustomObject]@{}
        contributorGroupIds = @()
        earnedAllowanceEnabled = $false
        timeRanges = @([PSCustomObject]@{ startMinute = 0; endMinute = 0 })
        rolloverEnabled = $false
    }

    $nightRule = [PSCustomObject]@{
        id = $NightRuleId
        name = "NightRule"
        appGroupId = $TargetGroupId
        allowedMinutes = [long]0
        guardianExtraTimeAllowed = $false
        scope = [PSCustomObject]@{
            includeAllApps = $false
            includedGroupIds = @($TargetGroupId)
            excludedGroupIds = @()
        }
    }
    $blockingRule = [PSCustomObject]@{
        id = $BlockingRuleId
        name = "BlockingRule"
        appGroupId = $TargetGroupId
        allowedMinutes = [long]0
        guardianExtraTimeAllowed = $true
        scope = [PSCustomObject]@{
            includeAllApps = $false
            includedGroupIds = @($TargetGroupId)
            excludedGroupIds = @()
        }
    }
    $usageRule = [PSCustomObject]@{
        id = $UsageRuleId
        name = "UsageRule"
        appGroupId = $TargetGroupId
        allowedMinutes = [long]1440
        guardianExtraTimeAllowed = $true
        scope = [PSCustomObject]@{
            includeAllApps = $false
            includedGroupIds = @($TargetGroupId)
            excludedGroupIds = @()
        }
    }
    $futureRule = [PSCustomObject]@{
        id = $FutureRuleId
        name = "FutureRule"
        appGroupId = $OtherGroupId
        allowedMinutes = [long]1440
        guardianExtraTimeAllowed = $true
        timeRanges = @(
            [PSCustomObject]@{
                startMinute = $FutureWindowStartMinute
                endMinute = (($FutureWindowStartMinute + 30) % 1440)
            }
        )
        scope = [PSCustomObject]@{
            includeAllApps = $false
            includedGroupIds = @($OtherGroupId)
            excludedGroupIds = @()
        }
    }

    foreach ($rule in @($nightRule, $blockingRule, $usageRule, $futureRule)) {
        foreach ($property in $sharedRuleValues.GetEnumerator()) {
            if (-not $rule.PSObject.Properties[$property.Key]) {
                $rule | Add-Member -MemberType NoteProperty -Name $property.Key -Value $property.Value
            }
        }
    }

    return [PSCustomObject]@{
        appGroups = @($targetGroup, $otherGroup)
        appRules = @($nightRule, $blockingRule, $usageRule, $futureRule)
    }
}

function Get-DeviceTimeInfo([string]$DateString = "") {
    if (-not $DateString) {
        $DateString = (adb shell "date +'%H %M %S'" | Out-String).Trim()
    }
    if ($DateString -match '(\d{1,2})\s+(\d{1,2})\s+(\d{1,2})') {
        $hour = [int]$matches[1]
        $minute = [int]$matches[2]
        $second = [int]$matches[3]
        $currentMinute = ($hour * 60) + $minute
        $nextMinute = ($currentMinute + 1) % 1440
        $secondsUntilNextMinute = 60 - $second
        $timeString = "{0:D2}:{1:D2}:{2:D2}" -f $hour, $minute, $second
        return [PSCustomObject]@{
            Hour = $hour
            Minute = $minute
            Second = $second
            CurrentMinute = $currentMinute
            NextMinute = $nextMinute
            SecondsUntilNextMinute = $secondsUntilNextMinute
            TimeString = $timeString
        }
    } else {
        Write-Error "Failed to parse time from device date output: '$DateString'"
        return $null
    }
}

function Wait-DeviceMinute([int]$TargetMinute) {
    $currentTime = Get-DeviceTimeInfo
    if ($currentTime.CurrentMinute -ne $TargetMinute) {
        $remaining = $currentTime.SecondsUntilNextMinute
        Write-Host "Device is at minute $($currentTime.TimeString). Waiting ${remaining}s for minute ${TargetMinute}:00..." -ForegroundColor Cyan
        Start-Sleep -Seconds $remaining
    } else {
        Write-Host "Current minute ($($currentTime.TimeString)) already reached target start minute ($TargetMinute)." -ForegroundColor Yellow
    }
}

# The enforcement time of app rules (docs/adr/0015) is a saved base plus the time since boot. Moving
# the base stands in for a changed device clock, which would need root and would disturb the device.
# Running processes keep the base they read, so restart Curbox after Set-DeviceClockAnchor.
function Get-ShiftedClockAnchor([string]$Anchor, [long]$ShiftMs) {
    if ($Anchor -notmatch '^(\d+) (-?\d+) (\d+) (\S+)$') { throw "Unexpected clock base: '$Anchor'" }
    return "$($Matches[1]) $([long]$Matches[2] + $ShiftMs) $($Matches[3]) $($Matches[4])"
}

function Get-DeviceClockAnchor([string]$PackageName = "neth.iecal.curbox.debug") {
    return (Get-TestDeviceShellOutput -Command "run-as $PackageName cat files/enforcement_clock").Trim()
}

function Set-DeviceClockAnchor([string]$Anchor, [string]$PackageName = "neth.iecal.curbox.debug") {
    if ($Anchor -notmatch '^\d+ -?\d+ \d+ \S+$') { throw "Unexpected clock base: '$Anchor'" }
    Invoke-TestDeviceShell -Command "run-as $PackageName sh -c 'printf %s ""$Anchor"" > files/enforcement_clock'"
    $stored = Get-DeviceClockAnchor -PackageName $PackageName
    if ($stored -cne $Anchor) { throw "The clock base was not stored. Read back: '$stored'" }
}

function New-TimeRangeAppRuleConfig(
    [string]$TargetPackage,
    [int]$StartMinute,
    [int]$EndMinute,
    [long]$AllowedMinutes = 0,
    [string]$TargetGroupId = "test-target-group-01",
    [string]$RuleId = "test-rule-timerange-01"
) {
    $groupTarget = New-TestAppGroup -GroupId $TargetGroupId -GroupName "테스트 타깃 앱" -Packages @($TargetPackage)

    $rule = [PSCustomObject]@{
        id = $RuleId
        name = "시간대 차단 테스트"
        isActive = $true
        weekdays = @(0, 1, 2, 3, 4, 5, 6)
        startMinute = $StartMinute
        endMinute = $EndMinute
        appGroupId = $TargetGroupId
        allowedMinutes = $AllowedMinutes
        usageConditionEnabled = $false
        usageConditionMinutes = 0
        contributorGroupConditionMinutes = [PSCustomObject]@{}
        contributorGroupIds = @()
        earnedAllowanceEnabled = $false
        guardianExtraTimeAllowed = $true
        timeRanges = @(
            [PSCustomObject]@{
                startMinute = $StartMinute
                endMinute = $EndMinute
            }
        )
        scope = [PSCustomObject]@{
            includeAllApps = $false
            includedGroupIds = @($TargetGroupId)
            excludedGroupIds = @()
        }
    }

    return [PSCustomObject]@{
        appGroups = @($groupTarget)
        appRules = @($rule)
    }
}

function New-DailyLimitAppRuleConfig(
    [string]$TargetPackage,
    [long]$AllowedMinutes = 1,
    [string]$RuleName = "일일 허용량 제한",
    [string]$TargetGroupId = "test-target-group-01",
    [string]$RuleId = "test-rule-dailylimit-01"
) {
    $groupTarget = New-TestAppGroup -GroupId $TargetGroupId -GroupName "테스트 타깃 앱" -Packages @($TargetPackage)

    $rule = [PSCustomObject]@{
        id = $RuleId
        name = $RuleName
        isActive = $true
        weekdays = @(0, 1, 2, 3, 4, 5, 6)
        startMinute = 0
        endMinute = 0
        appGroupId = $TargetGroupId
        allowedMinutes = $AllowedMinutes
        usageConditionEnabled = $false
        usageConditionMinutes = 0
        contributorGroupConditionMinutes = [PSCustomObject]@{}
        contributorGroupIds = @()
        earnedAllowanceEnabled = $false
        guardianExtraTimeAllowed = $true
        timeRanges = @(
            [PSCustomObject]@{
                startMinute = 0
                endMinute = 0
            }
        )
        scope = [PSCustomObject]@{
            includeAllApps = $false
            includedGroupIds = @($TargetGroupId)
            excludedGroupIds = @()
        }
    }

    return [PSCustomObject]@{
        appGroups = @($groupTarget)
        appRules = @($rule)
    }
}

function Test-AppRuleSkip($OverrideState, [string]$RuleId, [long]$MinSkipUntilMs = 0) {
    if (-not $OverrideState -or -not $RuleId) {
        return $false
    }
    $skips = if ($OverrideState.PSObject.Properties['skips']) {
        $OverrideState.skips
    } elseif ($OverrideState -is [System.Collections.IEnumerable] -and $OverrideState -isnot [string]) {
        $OverrideState
    } else {
        $null
    }
    if (-not $skips) {
        return $false
    }
    foreach ($skip in $skips) {
        if ($skip.ruleId -eq $RuleId) {
            $until = [long]$skip.skipUntilMs
            if ($until -gt $MinSkipUntilMs) {
                return $true
            }
        }
    }
    return $false
}

function Test-GuardianAuthConfig($SettingsOrAuth) {
    if (-not $SettingsOrAuth) {
        return $false
    }
    $auth = if ($SettingsOrAuth.PSObject.Properties['guardianAuthConfig']) {
        $SettingsOrAuth.guardianAuthConfig
    } else {
        $SettingsOrAuth
    }
    if (-not $auth) {
        return $false
    }
    $hasSalt = ($auth.PSObject.Properties['passwordSalt'] -and -not [string]::IsNullOrWhiteSpace($auth.passwordSalt))
    $hasVerifier = ($auth.PSObject.Properties['passwordVerifier'] -and -not [string]::IsNullOrWhiteSpace($auth.passwordVerifier))
    return ($hasSalt -and $hasVerifier)
}

function Set-DeviceGuardianAuthConfig($GuardianAuthConfig, [string]$PackageName = "neth.iecal.curbox.debug") {
    Set-DeviceSettingsFields -Fields @{ guardianAuthConfig = $GuardianAuthConfig } -PackageName $PackageName
    Invoke-TestDeviceShell -Command "am broadcast -a neth.iecal.curbox.refresh.app_rules -p $PackageName"
    Start-Sleep -Seconds 1
    return $true
}

# Defaults mirror Settings.kt, GuardianAuthConfig.kt and AppRule.kt, so "clean" means a fresh install for these fields.
function Get-DeviceTestBaselineFields($Settings) {
    $fields = [ordered]@{
        guardianAuthConfig = [ordered]@{
            passwordSalt = ""
            passwordVerifier = ""
            kdfAlgorithm = "PBKDF2WithHmacSHA256"
            kdfIterations = 120000
        }
        appRuleSnapshot = [ordered]@{ appGroups = @(); appRules = @() }
        appRuleOverrideState = [ordered]@{ useDayId = ""; useDayGenerationStartedAtMs = 0; grants = @(); skips = @() }
        appRuleRolloverState = [ordered]@{ pools = [ordered]@{} }
        manualFocusGroups = @()
        activeManualFocusGroupId = [ordered]@{ second = 0 }
    }
    # Only APP_RULES entries are dropped; other fields' pending changes and the delay settings stay as the user left them.
    $delay = if ($Settings -and $Settings.PSObject.Properties['settingsChangeDelayConfig2']) { $Settings.settingsChangeDelayConfig2 } else { $null }
    if ($delay -and $delay.PSObject.Properties['pendingChanges'] -and
        @($delay.pendingChanges | Where-Object { $_.field -eq "APP_RULES" }).Count -gt 0) {
        $copy = $delay | ConvertTo-Json -Depth 25 | ConvertFrom-Json
        $copy.pendingChanges = @($delay.pendingChanges | Where-Object { $_.field -ne "APP_RULES" })
        $fields['settingsChangeDelayConfig2'] = $copy
    }
    return $fields
}

# Returns one message per leftover; an empty result means the settings are in the test baseline.
function Get-DeviceTestBaselineViolations($Settings) {
    if (-not $Settings) { return @("settings are missing") }
    $violations = @()
    $auth = if ($Settings.PSObject.Properties['guardianAuthConfig']) { $Settings.guardianAuthConfig } else { $null }
    if ($auth -and (-not [string]::IsNullOrEmpty([string]$auth.passwordVerifier) -or -not [string]::IsNullOrEmpty([string]$auth.passwordSalt))) {
        $violations += "guardian password material is stored"
    }
    $snapshot = if ($Settings.PSObject.Properties['appRuleSnapshot']) { $Settings.appRuleSnapshot } else { $null }
    if ($snapshot) {
        if (@($snapshot.appRules).Count -gt 0) { $violations += "appRuleSnapshot has $(@($snapshot.appRules).Count) rule(s)" }
        if (@($snapshot.appGroups).Count -gt 0) { $violations += "appRuleSnapshot has $(@($snapshot.appGroups).Count) group(s)" }
    }
    $overrides = if ($Settings.PSObject.Properties['appRuleOverrideState']) { $Settings.appRuleOverrideState } else { $null }
    if ($overrides) {
        if (@($overrides.grants).Count -gt 0) { $violations += "appRuleOverrideState has $(@($overrides.grants).Count) grant(s)" }
        if (@($overrides.skips).Count -gt 0) { $violations += "appRuleOverrideState has $(@($overrides.skips).Count) skip(s)" }
    }
    $rollover = if ($Settings.PSObject.Properties['appRuleRolloverState']) { $Settings.appRuleRolloverState } else { $null }
    if ($rollover -and $rollover.pools) {
        $poolCount = if ($rollover.pools -is [System.Collections.IDictionary]) { $rollover.pools.Count } else { @($rollover.pools.PSObject.Properties).Count }
        if ($poolCount -gt 0) { $violations += "appRuleRolloverState has $poolCount pool(s)" }
    }
    $delay = if ($Settings.PSObject.Properties['settingsChangeDelayConfig2']) { $Settings.settingsChangeDelayConfig2 } else { $null }
    if ($delay -and $delay.PSObject.Properties['pendingChanges']) {
        $pending = @($delay.pendingChanges | Where-Object { $_.field -eq "APP_RULES" }).Count
        if ($pending -gt 0) { $violations += "$pending pending APP_RULES settings change(s)" }
    }
    $focusGroups = @($Settings.manualFocusGroups | Where-Object { $null -ne $_ })
    if ($focusGroups.Count -gt 0) { $violations += "manualFocusGroups has $($focusGroups.Count) entry(s)" }
    # Stored focus mode that is off has no "first" key, because Gson leaves out null.
    $activeFocus = if ($Settings.PSObject.Properties['activeManualFocusGroupId']) { $Settings.activeManualFocusGroupId } else { $null }
    if ($activeFocus -and $activeFocus.PSObject.Properties['first'] -and $null -ne $activeFocus.first) {
        $violations += "manual focus mode is on"
    }
    return @($violations)
}

# Puts the test-relevant settings in a known clean state through the patch seam, then reads them back.
# Leftover rules or a stored guardian password from an earlier aborted run otherwise change what a test sees.
function Reset-DeviceTestBaseline([string]$PackageName = "neth.iecal.curbox.debug") {
    # A stopped package drops the patch broadcast, so start it first (same reason as Restore-DeviceSettings).
    if ((Get-TestDeviceShellOutput -Command "dumpsys package $PackageName") -match 'User 0:[^\r\n]*stopped=true') {
        Start-TestApp -PackageName $PackageName -ActivityName "neth.iecal.curbox.ui.activity.FragmentActivity"
        Invoke-TestDeviceShell -Command "input keyevent 3"
    }
    $fields = Get-DeviceTestBaselineFields (Get-DeviceSettings -PackageName $PackageName -AsObject)
    Set-DeviceSettingsFields -Fields $fields -PackageName $PackageName
    Invoke-TestDeviceShell -Command "am broadcast -a neth.iecal.curbox.refresh.app_rules -p $PackageName"
    Start-Sleep -Seconds 1
    $violations = @(Get-DeviceTestBaselineViolations (Get-DeviceSettings -PackageName $PackageName -AsObject))
    if ($violations.Count -gt 0) {
        throw "Device test baseline reset left leftovers: $($violations -join '; ')"
    }
}

function Get-DeviceProcessPid([string]$ProcessOutput = "", [string]$ProcessName = "neth.iecal.curbox.debug:app_blocker_service") {
    if (-not $PSBoundParameters.ContainsKey('ProcessOutput')) {
        $ProcessOutput = (adb shell "ps -ef" | Out-String)
        if (-not $ProcessOutput -or $ProcessOutput -notmatch [regex]::Escape($ProcessName)) {
            $ProcessOutput = (adb shell "ps" | Out-String)
        }
    }
    if ([string]::IsNullOrWhiteSpace($ProcessOutput)) {
        return $null
    }
    foreach ($line in ($ProcessOutput -split "`r?`n")) {
        $trimmed = $line.Trim()
        if (-not $trimmed) { continue }
        $tokens = -split $trimmed
        if ($tokens[0] -eq "UID" -or $tokens[0] -eq "USER") { continue }
        if ($tokens[-1] -eq "grep" -or $tokens[-1] -eq "sh" -or ($tokens -contains "grep")) { continue }

        if ($tokens.Count -ge 2 -and $tokens[1] -match '^\d+$') {
            $cmd = $tokens[-1]
            if ($cmd -eq $ProcessName) {
                return [int]$tokens[1]
            }
        }
    }
    return $null
}

function Test-AccessibilityServiceBound(
    [string]$DumpsysOutput = "",
    [string]$PackageName = "neth.iecal.curbox.debug",
    [string]$ServiceName = "neth.iecal.curbox.services.AppBlockerService",
    [string]$ActivityServicesOutput = ""
) {
    $component = "$PackageName/$ServiceName"
    if (-not $PSBoundParameters.ContainsKey('DumpsysOutput') -and -not $PSBoundParameters.ContainsKey('ActivityServicesOutput')) {
        $DumpsysOutput = (adb shell "dumpsys accessibility" | Out-String)
    }
    # Android can list a service as bound and crashed at once. It then sends the service no events, so nothing is blocked.
    if ($DumpsysOutput -match "(?m)^\s*Crashed services:.*\{$([regex]::Escape($component))\}") { return $false }
    if (-not $PSBoundParameters.ContainsKey('ActivityServicesOutput')) {
        $ActivityServicesOutput = (adb shell "dumpsys activity services $component" | Out-String)
    }
    $escapedComponent = [regex]::Escape($component)
    $escapedProcess = [regex]::Escape("${PackageName}:app_blocker_service")
    # Accessibility's bound list identifies services by label, which both builds share.
    $records = $ActivityServicesOutput -split '(?m)^\s*\* ServiceRecord\{'
    foreach ($record in $records) {
        $record = ($record -split '(?m)^\s*Connection bindings to services:', 2)[0]
        if ($record -match "^[^}]*\s$escapedComponent(?:\s[^}]*)?\}" -and
            $record -match "app=ProcessRecord\{[^}]*\s\d+:$escapedProcess/" -and
            $record -match 'requested=true\s+received=true\s+hasBound=true' -and
            $record -match 'Client AppBindRecord\{[^\r\n]*\d+:system/\d+' -and
            $record -match "ConnectionRecord\{[^}]*\s$escapedComponent(?:[:}\s])") {
            return $true
        }
    }
    return $false
}

function Stop-ServiceProcess([int]$TargetPid, [string]$ProcessName = "neth.iecal.curbox.debug:app_blocker_service", [switch]$AllowCrashFallback) {
    if ($TargetPid -le 0) {
        return $false
    }
    if ($ProcessName -notmatch '^[a-zA-Z0-9_.]+(?::[a-zA-Z0-9_.]+)?$' -or
        (Get-DeviceProcessPid -ProcessName $ProcessName) -ne $TargetPid) {
        return $false
    }
    $packageName = ($ProcessName -split ':', 2)[0]
    adb shell "run-as $packageName kill -9 $TargetPid" | Out-Null
    Start-Sleep -Milliseconds 300
    $currentPid = Get-DeviceProcessPid -ProcessName $ProcessName
    if ($currentPid -eq $TargetPid -and $AllowCrashFallback -and $ProcessName -ceq "neth.iecal.curbox.debug:app_blocker_service") {
        adb shell "am crash $TargetPid" | Out-Null
    }
    return $true
}

# The crash screen stays in the Curbox task and covers the app the next time a script opens it.
function Close-CrashLogScreen([string]$PackageName = "neth.iecal.curbox.debug") {
    Invoke-TestDeviceShell -Command "am start -n $PackageName/neth.iecal.curbox.ui.activity.FragmentActivity"
    for ($attempt = 0; $attempt -lt 3; $attempt++) {
        Start-Sleep -Seconds 2
        if ((Get-TestDeviceShellOutput -Command "dumpsys window | grep mCurrentFocus") -notmatch 'CrashLogActivity') { return }
        Invoke-TestDeviceShell -Command "input keyevent 4" # BACK
    }
    Write-Host "[WARN] The Curbox crash screen may still be open." -ForegroundColor Yellow
}

function Restart-TestCurboxCold(
    $AccessibilitySettings,
    [int]$TimeoutSeconds = 30,
    [string]$PackageName = "neth.iecal.curbox.debug",
    [string]$ProcessName = "${PackageName}:app_blocker_service",
    [string]$ActivityName = "neth.iecal.curbox.ui.activity.FragmentActivity",
    [string]$IntentArguments = ""
) {
    if (-not $AccessibilitySettings) {
        throw "Accessibility settings backup is required before restarting Curbox."
    }
    $serviceComponent = "$PackageName/neth.iecal.curbox.services.AppBlockerService"
    $enabledComponents = @(([string]$AccessibilitySettings.EnabledServices) -split ":" | Where-Object { $_ })
    $shouldBind = [string]$AccessibilitySettings.AccessibilityEnabled -eq "1" -and $enabledComponents -contains $serviceComponent
    $initialPid = Get-DeviceProcessPid -ProcessName $ProcessName
    try {
        Disable-AccessibilityService -PackageName $PackageName | Out-Null
        Invoke-TestDeviceShell -Command "am force-stop $PackageName"
        $stopWait = [System.Diagnostics.Stopwatch]::StartNew()
        do {
            $mainPid = Get-DeviceProcessPid -ProcessName $PackageName
            $servicePid = Get-DeviceProcessPid -ProcessName $ProcessName
            if (-not $mainPid -and -not $servicePid) { break }
            Start-Sleep -Milliseconds 500
        } while ($stopWait.Elapsed.TotalSeconds -lt $TimeoutSeconds)
        if ($mainPid -or $servicePid) { throw "Curbox processes did not stop for a cold restart." }
        Start-TestApp -PackageName $PackageName -ActivityName $ActivityName -IntentArguments $IntentArguments
    } finally {
        Restore-DeviceAccessibilitySettings -AccessibilitySettings $AccessibilitySettings
    }
    if (-not $shouldBind) {
        return [PSCustomObject]@{ Skipped = $true; ProcessId = $null }
    }
    $wait = [System.Diagnostics.Stopwatch]::StartNew()
    while ($wait.Elapsed.TotalSeconds -lt $TimeoutSeconds) {
        $currentPid = Get-DeviceProcessPid -ProcessName $ProcessName
        if ($currentPid -and (!$initialPid -or $currentPid -ne $initialPid) -and (Test-AccessibilityServiceBound -PackageName $PackageName)) {
            return [PSCustomObject]@{ Skipped = $false; ProcessId = [int]$currentPid }
        }
        Start-Sleep -Milliseconds 500
    }
    Save-AccessibilityBindingDiagnostics -PackageName $PackageName
    return [PSCustomObject]@{ Skipped = $false; ProcessId = $null }
}

function Restart-DeviceAccessibilityServiceIfEnabled(
    $AccessibilitySettings,
    [int]$TimeoutSeconds = 30,
    [string]$PackageName = "neth.iecal.curbox.debug",
    [string]$ProcessName = "${PackageName}:app_blocker_service"
) {
    if (-not $AccessibilitySettings) { throw "Accessibility settings backup is required before restarting the service." }
    $component = "$PackageName/neth.iecal.curbox.services.AppBlockerService"
    $enabled = @(([string]$AccessibilitySettings.EnabledServices) -split ":" | Where-Object { $_ })
    if ([string]$AccessibilitySettings.AccessibilityEnabled -ne "1" -or $enabled -notcontains $component) {
        return [PSCustomObject]@{ Skipped = $true; ProcessId = $null }
    }
    return (Restart-TestCurboxCold -AccessibilitySettings $AccessibilitySettings -TimeoutSeconds $TimeoutSeconds -PackageName $PackageName -ProcessName $ProcessName)
}

# A failed connection is rare and turning accessibility off and on erases its traces, so they are saved first.
function Save-AccessibilityBindingDiagnostics([string]$PackageName = "neth.iecal.curbox.debug") {
    $commands = @(
        "date",
        "settings get secure enabled_accessibility_services",
        "dumpsys accessibility",
        "dumpsys activity services $PackageName/neth.iecal.curbox.services.AppBlockerService",
        "ps -A -o PID,ETIME,NAME | grep $PackageName",
        "logcat -d -v threadtime -t 5000"
    )
    $path = Join-Path ([IO.Path]::GetTempPath()) "curbox-accessibility-$(Get-Date -Format 'yyyyMMdd-HHmmss-fff').txt"
    foreach ($command in $commands) {
        try { $output = Get-TestDeviceShellOutput -Command $command } catch { $output = "failed: $_" }
        Add-Content -LiteralPath $path -Encoding UTF8 -Value "===== $command", $output
    }
    Write-Host "[WARN] The accessibility service is not bound. State saved to $path" -ForegroundColor Yellow
}

function Wait-AccessibilityServiceBound([string]$PackageName = "neth.iecal.curbox.debug", [int]$TimeoutSeconds = 15) {
    $timer = [System.Diagnostics.Stopwatch]::StartNew()
    do {
        if (Test-AccessibilityServiceBound -PackageName $PackageName) { return $true }
        Start-Sleep -Milliseconds 500
    } while ($timer.Elapsed.TotalSeconds -lt $TimeoutSeconds)
    Save-AccessibilityBindingDiagnostics -PackageName $PackageName
    return $false
}

function Ensure-AccessibilityServiceBound([string]$PackageName = "neth.iecal.curbox.debug") {
    Enable-AccessibilityService -PackageName $PackageName | Out-Null
    if (Wait-AccessibilityServiceBound -PackageName $PackageName -TimeoutSeconds 15) { return $true }

    Write-Host "Accessibility service is not bound; retrying its connection once." -ForegroundColor Yellow
    if (-not (Disable-AccessibilityService -PackageName $PackageName)) { return $false }
    Enable-AccessibilityService -PackageName $PackageName | Out-Null
    return (Wait-AccessibilityServiceBound -PackageName $PackageName -TimeoutSeconds 45)
}

function Enable-AccessibilityService([string]$PackageName = "neth.iecal.curbox.debug", [string]$ServiceName = "neth.iecal.curbox.services.AppBlockerService") {
    $fullService = "$PackageName/$ServiceName"
    $enabledServices = Get-DeviceSecureSetting -Name "enabled_accessibility_services"
    $accessibilityEnabled = Get-DeviceSecureSetting -Name "accessibility_enabled"
    $serviceList = @($enabledServices -split ":" | Where-Object { $_ -and $_ -ne "null" })
    $needsServiceUpdate = $serviceList -notcontains $fullService
    $needsAccessibilityUpdate = $accessibilityEnabled -ne "1"

    if ($needsServiceUpdate) {
        $serviceList += $fullService
        Invoke-TestDeviceShell -Command "settings put secure enabled_accessibility_services $($serviceList -join ':')"
    }
    if ($needsAccessibilityUpdate) {
        Invoke-TestDeviceShell -Command "settings put secure accessibility_enabled 1"
    }
    if ($needsServiceUpdate -or $needsAccessibilityUpdate) {
        Start-Sleep -Seconds 2
    }
    return $true
}

function Disable-AccessibilityService([string]$PackageName = "neth.iecal.curbox.debug", [string]$ServiceName = "neth.iecal.curbox.services.AppBlockerService") {
    $fullService = "$PackageName/$ServiceName"
    $enabledServices = Get-DeviceSecureSetting -Name "enabled_accessibility_services"
    $serviceList = @($enabledServices -split ":" | Where-Object { $_ -and $_ -ne "null" })
    if ($serviceList -notcontains $fullService) {
        return $false
    }

    $remainingServices = @($serviceList | Where-Object { $_ -ne $fullService })
    if ($remainingServices.Count -eq 0) {
        Invoke-TestDeviceShell -Command "settings delete secure enabled_accessibility_services"
    } else {
        Invoke-TestDeviceShell -Command "settings put secure enabled_accessibility_services $($remainingServices -join ':')"
    }
    Start-Sleep -Seconds 2
    $actual = @( (Get-DeviceSecureSetting -Name "enabled_accessibility_services") -split ":" | Where-Object { $_ -and $_ -ne "null" })
    if (($actual -join ":") -ne ($remainingServices -join ":")) { throw "Accessibility service settings did not match the requested state." }
    return $true
}

function New-RolloverAppRuleConfig(
    [string]$TargetPackage,
    [int[]]$UnlockDays = @(0, 6),
    [long]$AllowedMinutes = 0,
    [string]$TargetGroupId = "test-target-group-01",
    [string]$RuleId = "test-rule-rollover-01"
) {
    $groupTarget = New-TestAppGroup -GroupId $TargetGroupId -GroupName "테스트 타깃 앱" -Packages @($TargetPackage)

    $rule = [PSCustomObject]@{
        id = $RuleId
        name = "이월 보호자 추가시간 테스트"
        isActive = $true
        weekdays = @(0, 1, 2, 3, 4, 5, 6)
        startMinute = 0
        endMinute = 0
        appGroupId = $TargetGroupId
        allowedMinutes = $AllowedMinutes
        usageConditionEnabled = $false
        usageConditionMinutes = 0
        contributorGroupConditionMinutes = [PSCustomObject]@{}
        contributorGroupIds = @()
        earnedAllowanceEnabled = $false
        guardianExtraTimeAllowed = $true
        rolloverEnabled = $true
        unlockDays = @($UnlockDays)
        timeRanges = @(
            [PSCustomObject]@{
                startMinute = 0
                endMinute = 0
            }
        )
        scope = [PSCustomObject]@{
            includeAllApps = $false
            includedGroupIds = @($TargetGroupId)
            excludedGroupIds = @()
        }
    }

    return [PSCustomObject]@{
        appGroups = @($groupTarget)
        appRules = @($rule)
    }
}

function New-RuleRolloverPool(
    [string]$RuleId,
    [long]$AccumulatedMinutes = 0,
    [string]$LastSettledUseDayId = ""
) {
    return [PSCustomObject]@{
        ruleId = $RuleId
        accumulatedMinutes = $AccumulatedMinutes
        lastSettledUseDayId = $LastSettledUseDayId
    }
}

function Test-AppRuleGuardianGrant(
    $OverrideState,
    [string]$RuleId,
    [long]$ExpectedGrantedMillis = 0,
    [bool]$IsFromAccumulatedPool = $false,
    [string]$ExpectedUseDayId = ""
) {
    if (-not $OverrideState -or -not $RuleId) {
        return $false
    }
    $grants = if ($OverrideState.PSObject.Properties['grants']) {
        $OverrideState.grants
    } elseif ($OverrideState -is [System.Collections.IEnumerable] -and $OverrideState -isnot [string]) {
        $OverrideState
    } else {
        $null
    }
    if (-not $grants) {
        return $false
    }
    foreach ($grant in $grants) {
        if ($grant.ruleId -eq $RuleId) {
            $millisMatch = ($ExpectedGrantedMillis -le 0 -or [long]$grant.grantedMillis -eq $ExpectedGrantedMillis)
            $fromPool = if ($grant.PSObject.Properties['isFromAccumulatedPool']) { [bool]$grant.isFromAccumulatedPool } else { $false }
            $poolMatch = ($fromPool -eq $IsFromAccumulatedPool)
            $useDayMatch = ([string]::IsNullOrEmpty($ExpectedUseDayId) -or $grant.useDayId -eq $ExpectedUseDayId)
            if ($millisMatch -and $poolMatch -and $useDayMatch) {
                return $true
            }
        }
    }
    return $false
}

function Test-GuardianPinEntry([string]$Xml, [int]$ExpectedLength) {
    try {
        [xml]$doc = $Xml
        $node = $doc.SelectSingleNode('//node[@password="true"]')
        if ($node -and $ExpectedLength -eq 0 -and $node.GetAttribute('text') -eq 'Password') { return $true }
        return ($null -ne $node -and $node.GetAttribute('text').Length -eq $ExpectedLength)
    } catch {
        return $false
    }
}

function Get-GuardianPinUi {
    if ($script:DeviceTestPinUiDumpHandler -is [scriptblock]) { return (& $script:DeviceTestPinUiDumpHandler) }
    return Dump-UI
}

function Get-GuardianPinSubmitButton([string]$Xml) {
    try {
        [xml]$doc = $Xml
        foreach ($selector in @(
            "//node[@resource-id='android:id/button1']",
            "//node[@class='android.widget.Button' and @text='계속']",
            "//node[@class='android.widget.Button' and @text='Continue']"
        )) {
            foreach ($node in @($doc.SelectNodes($selector))) {
                if ($node.GetAttribute('enabled') -ne 'true' -or $node.GetAttribute('visible-to-user') -eq 'false') { continue }
                $bounds = [regex]::Match($node.GetAttribute('bounds'), '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$')
                if (-not $bounds.Success) { continue }
                $x1, $y1, $x2, $y2 = 1..4 | ForEach-Object { [int]$bounds.Groups[$_].Value }
                if ($x2 -gt $x1 -and $y2 -gt $y1) {
                    return @{ Found = $true; X = [int](($x1 + $x2) / 2); Y = [int](($y1 + $y2) / 2) }
                }
            }
        }
    } catch { }
    return @{ Found = $false }
}

function Submit-GuardianPin([string]$PinValue) {
    if ($PinValue -notmatch '^\d{1,32}$') {
        Write-Fail "Guardian PIN must contain 1 to 32 digits."
        return $false
    }
    $pinDialogPattern = 'guardian_enter_password|Enter guardian password|비밀번호 입력|Password|Guardian authentication|보호자 인증'
    $uiPinDialog = Wait-For-UI $pinDialogPattern 6
    if ($uiPinDialog -notmatch $pinDialogPattern) {
        Write-Fail "Guardian PIN input dialog was NOT displayed."
        return $false
    }

    $nodePin = Get-NodeBounds $uiPinDialog 'password="true"'
    if (-not $nodePin.Found) {
        $nodePin = Get-NodeBounds $uiPinDialog 'class="android.widget.EditText"'
    }
    if (-not $nodePin.Found) {
        $nodePin = Get-NodeBounds $uiPinDialog 'text="Password"'
    }

    if (-not $nodePin.Found) {
        Write-Fail "Could not locate PIN EditText node in UI dump."
        return $false
    }

    Invoke-TestDeviceShell -Command "input tap $($nodePin.X) $($nodePin.Y)"
    Start-Sleep -Milliseconds 500
    $uiAfterTyping = ''
    $entered = $false
    for ($attempt = 0; $attempt -lt 2 -and -not $entered; $attempt++) {
        $uiAfterTyping = Get-GuardianPinUi
        if ($uiAfterTyping -notmatch $pinDialogPattern) { break }
        $nodePin = Get-NodeBounds $uiAfterTyping 'password="true"'
        if (-not $nodePin.Found) { break }
        Invoke-TestDeviceShell -Command "input tap $($nodePin.X) $($nodePin.Y)"
        $clearKeys = (@('67') * 64) -join ' '
        Invoke-TestDeviceShell -Command "input keyevent 123 $clearKeys"
        $clearedUi = Get-GuardianPinUi
        if (-not (Test-GuardianPinEntry -Xml $clearedUi -ExpectedLength 0)) { continue }
        Invoke-TestDeviceShell -Command "input text $PinValue"
        $entryWait = [System.Diagnostics.Stopwatch]::StartNew()
        do {
            $uiAfterTyping = Get-GuardianPinUi
            $entered = Test-GuardianPinEntry -Xml $uiAfterTyping -ExpectedLength $PinValue.Length
            if (-not $entered) { Start-Sleep -Milliseconds 250 }
        } while (-not $entered -and $entryWait.Elapsed.TotalSeconds -lt 3)
    }
    if (-not $entered) {
        Write-Fail "Guardian PIN field did not contain the expected number of characters."
        return $false
    }
    $inputMethodState = Get-TestDeviceShellOutput -Command "dumpsys input_method"
    if ($inputMethodState -match 'mInputShown=true') {
        Invoke-TestDeviceShell -Command "input keyevent 4"
    }
    $buttonWait = [System.Diagnostics.Stopwatch]::StartNew()
    $button = @{ Found = $false }
    do {
        $uiAfterTyping = Get-GuardianPinUi
        if ($uiAfterTyping -match $pinDialogPattern -and (Test-GuardianPinEntry -Xml $uiAfterTyping -ExpectedLength $PinValue.Length)) {
            $button = Get-GuardianPinSubmitButton -Xml $uiAfterTyping
        }
        if (-not $button.Found) { Start-Sleep -Milliseconds 250 }
    } while (-not $button.Found -and $buttonWait.Elapsed.TotalSeconds -lt 6)
    if (-not $button.Found) {
        Write-Fail "Guardian PIN submit button was not found."
        return $false
    }
    Invoke-TestDeviceShell -Command "input tap $($button.X) $($button.Y)"
    return $true
}

function Get-RuleRolloverPool(
    $SettingsOrRolloverState,
    [string]$RuleId
) {
    if (-not $SettingsOrRolloverState -or -not $RuleId) {
        return $null
    }
    $rolloverState = if ($SettingsOrRolloverState.PSObject.Properties['appRuleRolloverState']) {
        $SettingsOrRolloverState.appRuleRolloverState
    } else {
        $SettingsOrRolloverState
    }
    if (-not $rolloverState -or -not $rolloverState.PSObject.Properties['pools']) {
        return $null
    }
    $pools = $rolloverState.pools
    if ($pools.PSObject.Properties[$RuleId]) {
        return $pools.$RuleId
    }
    return $null
}

function Set-DeviceRolloverState($RolloverState, [string]$PackageName = "neth.iecal.curbox.debug") {
    Set-DeviceSettingsFields -Fields @{ appRuleRolloverState = $RolloverState } -PackageName $PackageName
    Invoke-TestDeviceShell -Command "am broadcast -a neth.iecal.curbox.refresh.app_rules -p $PackageName"
    Start-Sleep -Seconds 1
    return $true
}

function Set-DeviceUseDayResetTime([int]$Hour, [int]$Minute, [string]$PackageName = "neth.iecal.curbox.debug") {
    if ($Hour -lt 0 -or $Hour -gt 23 -or $Minute -lt 0 -or $Minute -gt 59) {
        Write-Error "Use-day reset time must be a valid local clock time."
        return $false
    }

    Set-DeviceSettingsFields -Fields @{ useDayResetHour = $Hour; useDayResetMinute = $Minute } -PackageName $PackageName
    Invoke-TestDeviceShell -Command "am broadcast -a neth.iecal.curbox.refresh.app_rules -p $PackageName"
    Start-Sleep -Seconds 1
    return $true
}



<#
.SYNOPSIS
    Builds the Settings fields that turn manual focus mode on for one selected app.
#>
function New-FocusModeSettingsFields(
    [string]$SelectedPackage,
    [ValidateSet("BLOCK_SELECTED", "BLOCK_ALL_EXCEPT_SELECTED")][string]$BlockMode,
    [long]$EndTimeMs,
    [string]$GroupId = "test-focus-group"
) {
    return @{
        manualFocusGroups = @(@{
            groupId = $GroupId
            groupName = $GroupId
            packages = @($SelectedPackage)
            keywords = @()
            blockMode = $BlockMode
            exitable = $true
            autoTurnOnDnd = $false
        })
        activeManualFocusGroupId = @{ first = $GroupId; second = $EndTimeMs }
    }
}

<#
.SYNOPSIS
    Judges one focus mode step from ActivityTaskManager START lines (logcat -v epoch) and window focus.
.DESCRIPTION
    LaunchPackages holds the one or two apps the step opened, in order. Status is PASS, FAIL, or
    INVALID. INVALID means the step did not test what it claims: an app did not start, or the
    second launch did not come within MaxReopenGapMs after Home. An INVALID step is not a pass.
    Home and target STARTs at or before SinceMs are ignored.
#>
function Get-FocusModeStepVerdict(
    [string]$LogcatText,
    [string]$RawFocus,
    [long]$SinceMs,
    [string[]]$LaunchPackages,
    [int]$ExpectedHomeStarts,
    [string]$FrontPackage,
    [bool]$ExpectedInFront,
    # The blocker ignores events for 1000ms after it presses Home, and counts from when the event
    # arrives, not from the START line. A second launch close to 1000ms is judged by the normal path.
    [int]$MaxReopenGapMs = 700
) {
    $homeStarts = 0
    $launched = 0
    $homeAfterFirstMs = $null
    $gapMs = $null
    foreach ($line in ($LogcatText -split "`r?`n")) {
        $time = [regex]::Match($line, '^\s*(?<s>\d+)\.(?<ms>\d{3})\s')
        if (-not $time.Success -or $line -notmatch 'START u0 ') { continue }
        $timeMs = ([long]$time.Groups['s'].Value * 1000) + [long]$time.Groups['ms'].Value
        if ($timeMs -le $SinceMs) { continue }
        if ($line -match 'category\.HOME') {
            $homeStarts++
            if ($launched -eq 1) { $homeAfterFirstMs = $timeMs }
        } elseif ($launched -lt $LaunchPackages.Count -and
            $line -match ('cmp=' + [regex]::Escape($LaunchPackages[$launched]) + '/')) {
            $launched++
            if ($launched -eq 2 -and $null -ne $homeAfterFirstMs) { $gapMs = $timeMs - $homeAfterFirstMs }
        }
    }

    $status = "PASS"
    $reason = "Home STARTs: $homeStarts"
    if ($launched -lt $LaunchPackages.Count) {
        $status = "INVALID"; $reason = "no START line for $($LaunchPackages[$launched])"
    } elseif ($LaunchPackages.Count -eq 2 -and $homeStarts -gt 0 -and $null -eq $gapMs) {
        $status = "INVALID"; $reason = "the second launch came before Home"
    } elseif ($LaunchPackages.Count -eq 2 -and $null -ne $gapMs -and $gapMs -gt $MaxReopenGapMs) {
        $status = "INVALID"; $reason = "the second launch came ${gapMs}ms after Home, over ${MaxReopenGapMs}ms"
    } elseif ($homeStarts -ne $ExpectedHomeStarts) {
        $status = "FAIL"; $reason = "expected $ExpectedHomeStarts Home START(s), saw $homeStarts"
    } elseif ($RawFocus -notmatch 'mCurrentFocus=Window\{') {
        $status = "FAIL"; $reason = "no focused window to read: $RawFocus"
    } elseif ((Test-TargetAppFocused -RawFocus $RawFocus -PackageName $FrontPackage) -ne $ExpectedInFront) {
        $state = if ($ExpectedInFront) { "is not in front" } else { "stayed in front" }
        $status = "FAIL"; $reason = "$FrontPackage ${state}: $RawFocus"
    }
    return [pscustomobject]@{ Status = $status; Reason = $reason; HomeStarts = $homeStarts; ReopenGapMs = $gapMs }
}

<#
.SYNOPSIS
    Builds a 0 minute rule for all apps that stops applying on its own.
.DESCRIPTION
    DeviceClock is the device's `date +'%H %M %S %w'` output (%w is 0 for Sunday,
    the same numbers the app uses). The rule covers only that weekday, from the
    current minute for DurationMinutes. It stays stored and applies again on the
    same weekday and time next week, so a test still has to remove it.
#>
function New-AllAppsAppRuleConfig(
    [string]$DeviceClock,
    [int]$DurationMinutes = 10,
    [string]$RuleId = "test-rule-allapps-01"
) {
    # The app reads equal start and end minutes as a full 24 hours.
    if ($DurationMinutes -lt 1 -or $DurationMinutes -gt 60) {
        throw "DurationMinutes must be 1 to 60, got $DurationMinutes."
    }
    if ($DeviceClock -notmatch '^\s*(\d{1,2}) (\d{1,2}) \d{1,2} ([0-6])\s*$') {
        throw "Cannot read the device clock: '$DeviceClock'"
    }
    $startMinute = ([int]$Matches[1] * 60) + [int]$Matches[2]
    $weekday = [int]$Matches[3]
    $endMinute = ($startMinute + $DurationMinutes) % 1440

    $rule = [PSCustomObject]@{
        id = $RuleId
        name = "All apps test rule"
        isActive = $true
        weekdays = @($weekday)
        startMinute = $startMinute
        endMinute = $endMinute
        appGroupId = ""
        allowedMinutes = 0
        guardianExtraTimeAllowed = $true
        timeRanges = @([PSCustomObject]@{ startMinute = $startMinute; endMinute = $endMinute })
        scope = [PSCustomObject]@{ includeAllApps = $true; includedGroupIds = @(); excludedGroupIds = @() }
    }
    return [PSCustomObject]@{ appGroups = @(); appRules = @($rule) }
}

# Package and activity of the default Home app, from `cmd package resolve-activity --brief`.
function Get-HomeActivityFromResolveOutput([string]$Output) {
    $component = @($Output -split "`r?`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ -match '^[\w.]+/[\w.$]+$' }) | Select-Object -Last 1
    if (-not $component) { throw "No Home activity in: '$Output'" }
    $packageName, $activityName = $component -split '/', 2
    # Without a default Home app Android answers with its own chooser.
    if ($packageName -eq 'android') { throw "No default Home app is set: '$component'" }
    return [pscustomobject]@{ PackageName = $packageName; ActivityName = $activityName }
}

<#
.SYNOPSIS
    Opens a screen, stays on it, and records what an app rule did there.
.DESCRIPTION
    Only guardian screen starts after this call began count, so call it after an
    earlier denial flow finished. FocusPattern is a regex for the screen that must
    keep the window focus. OverlayCount is the highest overlay count of any sample.
#>
function Measure-TestSurfaceBlocking(
    [string]$PackageName,
    [string]$ActivityName = "",
    [string]$FocusPattern,
    [int]$ObserveSeconds = 8,
    [int]$SettleMilliseconds = 1000
) {
    $sinceMs = Get-TestDeviceEpochTimeMs
    if (-not $sinceMs) { throw "Could not read the device clock." }
    $overlayCount = Start-TestAppSamplingBlockOverlay -PackageName $PackageName -ActivityName $ActivityName
    Start-Sleep -Milliseconds $SettleMilliseconds

    $watch = [System.Diagnostics.Stopwatch]::StartNew()
    $focusSamples = 0
    $focusMisses = 0
    $lastMissedFocus = ""
    do {
        $overlayCount = [math]::Max($overlayCount, (Get-TestDeviceBlockOverlayCount))
        $focus = Assert-WindowFocus -ExpectedActivity $FocusPattern -PassThru
        $focusSamples++
        if (-not $focus.Success) {
            $focusMisses++
            $lastMissedFocus = $focus.RawFocus
        }
        Start-Sleep -Milliseconds 300
    } while ($watch.Elapsed.TotalSeconds -lt $ObserveSeconds)

    $summary = Get-TestDeviceDenialFlowSummary -TargetPackage $PackageName -SinceMs $sinceMs
    return [pscustomobject]@{
        SinceMs = $sinceMs
        OverlayCount = $overlayCount
        GuardianStartCount = $summary.GuardianStartCount
        FocusSamples = $focusSamples
        FocusMisses = $focusMisses
        LastMissedFocus = $lastMissedFocus
    }
}

# One message per sign that the screen was blocked or never shown; empty means it was left alone.
function Get-SurfaceBlockingViolations($Measurement) {
    $violations = @()
    if ($Measurement.GuardianStartCount -ne 0) { $violations += "the guardian screen started $($Measurement.GuardianStartCount) time(s)" }
    if ($Measurement.OverlayCount -ne 0) { $violations += "$($Measurement.OverlayCount) block overlay window(s) were drawn" }
    if ($Measurement.FocusMisses -ne 0) {
        $violations += "the screen did not have focus in $($Measurement.FocusMisses) of $($Measurement.FocusSamples) samples: $($Measurement.LastMissedFocus)"
    }
    return @($violations)
}
