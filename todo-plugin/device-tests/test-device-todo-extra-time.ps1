param(
    [string]$TargetPackage = "neth.iecal.curbox.apitester",
    [string]$DeviceId = "",
    [Parameter(Mandatory = $true)][string]$LearningApkPath,
    [Parameter(Mandatory = $true)][string]$ExpectedApkSha256,
    [Parameter(Mandatory = $true)][string]$BuildToolsDirectory
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/../../device-tests/lib/device-test-common.ps1"
. "$PSScriptRoot/lib/learning-device-test-common.ps1"
if ($DeviceId) { $env:ANDROID_SERIAL = $DeviceId }
Assert-AdbDevice
Assert-LearningFakeApk $LearningApkPath $ExpectedApkSha256 $BuildToolsDirectory
if ($TargetPackage -ne 'neth.iecal.curbox.apitester') { throw 'This test requires the harmless API tester.' }

# Requires the common harness and a verified fake debug APK. The caller owns fixture reset.
# Pass one mutable state object to setup and cleanup, including when setup throws.
function New-TodoSyntheticChildState {
    [pscustomobject]@{ RegistrationMayBeOwned = $false; FixtureWritten = $false }
}
function Start-TodoSyntheticLearning {
    Start-TestApp -PackageName 'neth.iecal.curbox.debug' -ActivityName 'neth.iecal.curbox.ui.activity.FragmentActivity' -IntentArguments '-f 0x10008000 --es fragment learning' | Out-Null
    $ui = Wait-For-UI 'id/signIn|id/dashboard|password="true"' 20
    if ($ui -match 'password="true"' -and $ui -notmatch 'id/signIn|id/dashboard') { Submit-TestPin; $ui = Wait-For-UI 'id/signIn|id/dashboard' 20 }
    return $ui
}
function Initialize-TodoSyntheticChild($State, [string]$ReportDate) {
    if ($ReportDate -notmatch '^\d{8}$') { throw 'Synthetic report date must be yyyyMMdd.' }
    if ((Get-LearningRegistrationCount) -ne 0) { throw 'Synthetic setup requires no existing learning registrations.' }
    $fixture = "{`"revision`":`"childsetup`",`"children`": [{`"name`":`"Child1`",`"users`":{`"MATH`":`"user1`"}}],`"reports`": [{`"user`":`"user1`",`"subject`":`"MATH`",`"date`":`"$ReportDate`",`"count`":2,`"learningSecondsByCategory`":{`"study`":180}}]}"
    $State.FixtureWritten = $true
    Set-LearningFixture $fixture
    $ui = Start-TodoSyntheticLearning
    if ($ui -match 'id/dashboard') {
        Refresh-SyntheticLearningDashboard $ui
    } else {
        Submit-SyntheticLearningSignIn $false
    }
    $ui = Wait-SyntheticChildAction 'Start watching' 20
    $State.RegistrationMayBeOwned = $true
    if (-not (Tap-Node $ui 'content-desc="Start watching"' 'Register synthetic child')) { throw 'Cannot register synthetic child.' }
    $watch = [Diagnostics.Stopwatch]::StartNew()
    while ($watch.Elapsed.TotalSeconds -lt 20) {
        if ((Get-LearningRegistrationCount) -eq 1) {
            $ui = Wait-SyntheticChildAction 'Stop watching' 20
            return
        }
        Start-Sleep -Seconds 1
    }
    throw 'Synthetic registration did not complete.'
}
function Connect-TodoSyntheticChild {
    $ui = Start-TodoSyntheticLearning
    if (-not (Tap-Node $ui 'resource-id="neth.iecal.curbox.debug:id/intervalSettings"' 'Learning settings')) { throw 'Cannot open learning settings.' }
    $ui = Wait-For-UI 'id/todo_connection_button' 15
    if (-not (Tap-Node $ui 'resource-id="neth.iecal.curbox.debug:id/todo_connection_button"' 'Connect Todo')) { throw 'Cannot open Todo connection.' }
    $ui = Wait-For-UI 'TodoTestRule' 15
    [xml]$dialog = $ui
    $automatic = $dialog.SelectSingleNode('//node[@class="android.widget.CheckBox"]')
    if (-not $automatic -or $automatic.enabled -ne 'false' -or $automatic.checked -ne 'false') { throw 'Automatic settlement must be off for a rule without rollover.' }
    if (-not (Tap-Node $ui 'resource-id="android:id/button1"' 'Confirm test rule')) { throw 'Cannot confirm test rule.' }
    $summary = 'text="(?:Connected|연결됨): Child1, TodoTestRule"'
    $ui = Wait-For-UI $summary 20
    if ($ui -notmatch $summary) { throw 'Learning settings did not show the saved child and rule.' }
    if (-not (Tap-Node $ui 'resource-id="android:id/button2"' 'Close learning settings')) { throw 'Cannot close learning settings.' }
}
function Remove-TodoSyntheticChild($State) {
    if (-not $State.RegistrationMayBeOwned) { return }
    $names = @(Get-LearningRegistrationNames)
    if ($names.Count -eq 0) { $State.RegistrationMayBeOwned = $false; return }
    if ($names.Count -ne 1 -or $names[0] -cne 'Child1') { throw 'Cannot safely remove registration: its identity changed.' }
    $ui = Start-TodoSyntheticLearning
    $ui = Wait-SyntheticChildAction 'Stop watching' 20
    [xml]$doc = $ui
    if (@($doc.SelectNodes('//node[@text="Child1"]')).Count -ne 1 -or @($doc.SelectNodes('//node[@content-desc="Stop watching"]')).Count -ne 1) { throw 'Cannot safely identify owned Child1 registration for cleanup.' }
    if (-not (Tap-Node $ui 'content-desc="Stop watching"' 'Remove synthetic registration')) { throw 'Cannot remove synthetic registration.' }
    $watch = [Diagnostics.Stopwatch]::StartNew()
    while ($watch.Elapsed.TotalSeconds -lt 20) {
        if ((Get-LearningRegistrationCount) -eq 0) { $State.RegistrationMayBeOwned = $false; return }
        Start-Sleep -Seconds 1
    }
    throw 'Synthetic registration remains.'
}

# Not force-stop: it leaves the package dropping broadcasts. The service must already be off.
function Stop-DebugCurboxProcesses {
    Invoke-TestDeviceShell -Command 'input keyevent 3' | Out-Null
    $stopTimer = [Diagnostics.Stopwatch]::StartNew()
    do {
        Invoke-TestDeviceShell -Command 'am kill neth.iecal.curbox.debug' | Out-Null
        Start-Sleep -Milliseconds 500
        $mainPid = Get-DeviceProcessPid -ProcessName 'neth.iecal.curbox.debug'
        $servicePid = Get-DeviceProcessPid -ProcessName 'neth.iecal.curbox.debug:app_blocker_service'
        if (-not $mainPid -and -not $servicePid) { return }
    } while ($stopTimer.Elapsed.TotalSeconds -lt 15)
    throw 'Debug processes did not stop.'
}

function Open-GrantForm([string]$Until = 'offer_minutes_input') {
    $ui = Wait-For-UI 'approval_add_time' 15
    if (-not (Tap-Node $ui 'resource-id="neth.iecal.curbox.debug:id/approval_add_time"' 'Change extra time')) { throw 'Cannot open extra time.' }
    return (Wait-For-UI $Until 15)
}
function Get-InputText([string]$Ui, [string]$Id) {
    [xml]$doc = $Ui
    $node = $doc.SelectSingleNode("//node[@resource-id='neth.iecal.curbox.debug:id/$Id']")
    if (-not $node) { throw "Missing $Id input." }
    return [string]$node.text
}
function Assert-Offer([string]$Ui, [string]$Expected) {
    $timer = [Diagnostics.Stopwatch]::StartNew()
    while ($timer.Elapsed.TotalSeconds -lt 20) {
        if ((Get-InputText $Ui 'additional_minutes_input') -eq '0' -and (Get-InputText $Ui 'offer_minutes_input') -eq $Expected) { return }
        Start-Sleep -Milliseconds 500
        $Ui = Dump-UI
    }
    throw "Expected manual 0 and Todo $Expected. UI: $Ui"
}
# A new lock screen, because the open one keeps the offer it already has.
function Open-GrantFormOnNewLockScreen([string]$FixtureJson, [string]$Sentence) {
    Set-LearningFixture $FixtureJson
    Invoke-TestDeviceShell -Command 'input keyevent 3'
    Start-Sleep -Seconds 2
    Start-TestApp -PackageName $TargetPackage
    $focus = Wait-ForWindowFocus -ExpectedActivity 'GuardianApprovalActivity' -TimeoutSeconds 15
    if (-not $focus.Success) { throw 'The blocker did not open guardian approval again.' }
    $ui = Open-GrantForm $Sentence
    if ($ui -notmatch $Sentence) { throw "Expected '$Sentence'. UI: $ui" }
    if ($ui -match 'offer_minutes_input') { throw 'A Todo input is shown although no time is offered.' }
    Write-Success "Shown: $($Matches[0])"
    return $ui
}
function Submit-TestPin {
    $ui = Wait-For-UI 'password="true"' 10
    [xml]$doc = $ui
    $node = $doc.SelectSingleNode('//node[@password="true"]')
    if (-not $node) { throw 'PIN field was not displayed.' }
    $bounds = Get-NodeBounds $ui 'password="true"'
    Invoke-TestDeviceShell -Command "input tap $($bounds.X) $($bounds.Y)"
    Invoke-TestDeviceShell -Command 'input keyevent 67 67 67 67 67 67 67 67'
    Invoke-TestDeviceShell -Command 'input text 1234'
    $ui = Dump-UI
    [xml]$doc = $ui
    $node = $doc.SelectSingleNode('//node[@password="true"]')
    if (-not $node -or ([string]$node.text).Length -ne 4) { throw 'PIN field did not contain four characters.' }
    Invoke-TestDeviceShell -Command 'input keyevent 4'
    $ui = Dump-UI
    if (-not (Tap-Node $ui 'resource-id="android:id/button1"' 'Continue')) { throw 'Cannot submit PIN.' }
}

# This precondition avoids touching an unrelated learning registration.
if ((Get-LearningRegistrationCount) -ne 0) { throw 'Remove existing fake learning registrations before running.' }
$existingFixture = Get-TestDeviceShellOutput -Command "run-as neth.iecal.curbox.debug sh -c 'if [ -e files/synthetic-learning-fixture.json ]; then echo PRESENT; else echo ABSENT; fi'"
if ($existingFixture.Trim() -ne 'ABSENT') { throw 'Remove the existing synthetic fixture before running.' }
$trust = Get-TestDeviceShellOutput -Command 'dumpsys trust'
if ($trust -notmatch '(?m)^\s*User [^\r\n]*\(current\):[^\r\n]*deviceLocked=0(?:,|\s|$)') { throw 'Unlock the device before running.' }
$epoch = Get-TestDeviceEpochTimeMs
if (-not $epoch) { throw 'Cannot read device time.' }
$dateRaw = (Get-TestDeviceShellOutput -Command "date +'%Y-%m-%d %H %M'").Trim()
if ($dateRaw -notmatch '^(\d{4}-\d{2}-\d{2})\s+(\d{1,2})\s+(\d{1,2})$') { throw 'Cannot read device local date.' }
$calendarDay = [datetime]::ParseExact($Matches[1], 'yyyy-MM-dd', [Globalization.CultureInfo]::InvariantCulture)
$minute = [int]$Matches[2] * 60 + [int]$Matches[3]
$original = Get-DeviceSettings -AsObject
if (-not $original) { throw 'Cannot read Curbox settings.' }
$reset = [int]$original.useDayResetHour * 60 + [int]$original.useDayResetMinute
if ([math]::Min(([math]::Abs($minute - $reset)), (1440 - [math]::Abs($minute - $reset))) -lt 5) { throw 'Run at least five minutes away from the use day boundary.' }
$useDay = if ($minute -lt $reset) { $calendarDay.AddDays(-1) } else { $calendarDay }
$dayId = $useDay.ToString('yyyy-MM-dd')
$reportDay = $useDay.ToString('yyyyMMdd')
if (@((Get-TodoAwardState $original).ledger | Where-Object { $_.childName -eq 'Child1' -and $_.useDayId -eq $dayId }).Count -ne 0) { throw 'The synthetic child already has an award on this use day.' }
function New-DailyFixture([string]$Revision, [string]$Report) {
    '{"revision":"' + $Revision + '","children": [{"name":"Child1","users":{"MATH":"user1"}}],"reports": [{"user":"user1","subject":"MATH","date":"' + $reportDay + '",' + $Report + '}]}'
}
$fixture = New-DailyFixture 'daily' '"count":2,"learningSecondsByCategory":{"study":150,"etc":120}'
$backup = Join-Path $env:TEMP ('curbox_todo_extra_' + [guid]::NewGuid().ToString('N') + '.json')
$seed = "$backup.seed"
$accessibility = Backup-DeviceAccessibilitySettings
$awakeSetting = Get-DeviceGlobalSetting 'stay_on_while_plugged_in'
if ($awakeSetting -notmatch '^(null|\d+)$') { throw 'Cannot read the stay awake setting.' }
$fixtureWritten = $false
$backupReady = $false

$childState = New-TodoSyntheticChildState
$fakeBackup = $null
try {
    Backup-DeviceSettings -DestinationPath $backup | Out-Null
    $backupReady = $true
    Set-DeviceAwake $true
    Invoke-TestDeviceShell -Command 'input keyevent 224'
    Invoke-TestDeviceShell -Command 'input keyevent 82'
    Disable-AccessibilityService | Out-Null
    Stop-DebugCurboxProcesses
    $fakeBackup = Backup-FakeLearningFiles
    $ruleId = 'test-todo-extra-time'
    $snapshot = New-RolloverAppRuleConfig -TargetPackage $TargetPackage -RuleId $ruleId -AllowedMinutes 0
    $snapshot.appRules[0].rolloverEnabled = $false
    $snapshot.appRules[0].name = 'TodoTestRule'
    $original | Add-Member -Force -NotePropertyName guardianAuthConfig -NotePropertyValue (New-GuardianPinAuthConfig -Pin '1234')
    $original | Add-Member -Force -NotePropertyName appRuleSnapshot -NotePropertyValue $snapshot
    $original | Add-Member -Force -NotePropertyName useDayGenerationStartedAtMs -NotePropertyValue $epoch
    Clear-TodoAwardState $original
    [IO.File]::WriteAllText($seed, ($original | ConvertTo-Json -Depth 30 -Compress), [Text.UTF8Encoding]::new($false))
    Restore-DeviceSettings -BackupPath $seed | Out-Null
    Start-TestApp -PackageName 'neth.iecal.curbox.debug' -ActivityName 'neth.iecal.curbox.ui.activity.FragmentActivity' -IntentArguments '-f 0x10008000 --es fragment learning'
    Enable-AccessibilityService | Out-Null
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $bound = $false
    while ($timer.Elapsed.TotalSeconds -lt 15) {
        if (Test-AccessibilityServiceBound) { $bound = $true; break }
        Start-Sleep -Milliseconds 500
    }
    if (-not $bound) { throw 'Debug accessibility service did not bind.' }
    Initialize-TodoSyntheticChild $childState $reportDay
    $fixtureWritten = $true
    Set-LearningFixture $fixture
    Connect-TodoSyntheticChild
    Start-Sleep -Seconds 2
    $linked = Get-DeviceSettings -AsObject
    if ((Get-TodoAwardState $linked).connection.ruleId -ne $ruleId -or (Get-TodoAwardState $linked).connection.childName -ne 'Child1') { throw 'Synthetic connection was not saved.' }
    Start-TestApp -PackageName $TargetPackage
    $focus = Wait-ForWindowFocus -ExpectedActivity 'GuardianApprovalActivity' -TimeoutSeconds 15
    if (-not $focus.Success) { throw 'The real blocker did not open guardian approval.' }
    $ui = Open-GrantForm
    Assert-Offer $ui '3'
    $ui = Dump-UI
    if (-not (Tap-Node $ui 'resource-id="android:id/button2"' 'Cancel')) { throw 'Cannot cancel grant.' }
    Start-Sleep -Seconds 1
    $cancelled = Get-DeviceSettings -AsObject
    if (@((Get-TodoAwardState $cancelled).ledger | Where-Object { $_.childName -eq 'Child1' -and $_.useDayId -eq $dayId }).Count -ne 0 -or @($cancelled.appRuleOverrideState.grants | Where-Object { $_.ruleId -eq $ruleId }).Count -ne 0) { throw 'Cancel unexpectedly granted time.' }
    $ui = Open-GrantForm
    Assert-Offer $ui '3'
    $input = Get-NodeBounds $ui 'resource-id="neth.iecal.curbox.debug:id/offer_minutes_input"'
    Invoke-TestDeviceShell -Command "input tap $($input.X) $($input.Y)"
    Invoke-TestDeviceShell -Command 'input keyevent 67 67 67 67 67'
    Invoke-TestDeviceShell -Command 'input text 1'
    Invoke-TestDeviceShell -Command 'input keyevent 4'
    $ui = Dump-UI
    if ((Get-InputText $ui 'offer_minutes_input') -ne '1') { throw 'Could not enter the partial Todo grant.' }
    if (-not (Tap-Node $ui 'resource-id="android:id/button1"' 'Apply')) { throw 'Cannot apply grant.' }
    Submit-TestPin
    Start-Sleep -Seconds 3
    $granted = Get-DeviceSettings -AsObject
    $grant = @($granted.appRuleOverrideState.grants | Where-Object { $_.ruleId -eq $ruleId })
    if ($grant.Count -ne 1 -or [long]$grant[0].grantedMillis -ne 60000 -or [long]$grant[0].contributedMillisByPlugin.todo -ne 60000 -or $grant[0].isFromAccumulatedPool) { throw 'Incorrect grant or source.' }
    $ledger = @((Get-TodoAwardState $granted).ledger | Where-Object { $_.childName -eq 'Child1' -and $_.useDayId -eq $dayId })
    if ($ledger.Count -ne 1 -or [long]$ledger[0].grantedMinutes -ne 1) { throw 'Incorrect Todo ledger.' }
    $focus = Wait-ForWindowFocus -ExpectedActivity $TargetPackage -TimeoutSeconds 15
    if (-not $focus.Success) { throw 'Approved allowance did not unblock the target.' }
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $blocked = $false
    while ($timer.Elapsed.TotalSeconds -lt 100) {
        if ((Assert-WindowFocus -ExpectedActivity 'GuardianApprovalActivity' -PassThru).Success) { $blocked = $true; break }
        Start-Sleep -Seconds 2
    }
    if (-not $blocked -or $timer.Elapsed.TotalSeconds -lt 50) { throw 'Allowance was not consumed before the next lock.' }
    $ui = Open-GrantForm
    Assert-Offer $ui '2'
    Open-GrantFormOnNewLockScreen (New-DailyFixture 'dailynone' '"count":1,"learningSecondsByCategory":{"study":60}') 'No (Todo|토도) time is left|더 줄 수 있는 (Todo|토도) 시간이 없어요' | Out-Null
    Open-GrantFormOnNewLockScreen (New-DailyFixture 'dailyfail' '"failure":"NETWORK"') 'Could not check (Todo|토도) time|(Todo|토도) 시간을 확인하지 못했어요' | Out-Null
    Open-GrantFormOnNewLockScreen (New-DailyFixture 'dailyslow' '"failure":"NETWORK","delayMillis":15000') 'Checking (Todo|토도) time|(Todo|토도) 시간을 확인하고 있어요' | Out-Null
    Write-Success 'Daily Todo approval, source, allowance, and remaining offer verified.'
} finally {
    $cleanupErrors = @()
    try { Remove-TodoSyntheticChild $childState } catch { $cleanupErrors += $_.Exception.Message }
    if ($backupReady) { try { Clear-TestAppRules | Out-Null } catch { $cleanupErrors += $_.Exception.Message } }
    try { if ($fixtureWritten -or $childState.FixtureWritten) { Reset-LearningFixture } } catch { $cleanupErrors += $_.Exception.Message }
    $cold = $false
    try { Disable-AccessibilityService | Out-Null; Stop-DebugCurboxProcesses; $cold = $true } catch { $cleanupErrors += $_.Exception.Message }
    try { if ($fakeBackup -and $cold) { Restore-FakeLearningFiles $fakeBackup } } catch { $cleanupErrors += $_.Exception.Message }
    if ($backupReady -and $cold) { try { Restore-DeviceSettings -BackupPath $backup | Out-Null } catch { $cleanupErrors += $_.Exception.Message } }
    if ($backupReady -and -not $cold) { $cleanupErrors += 'Settings restoration skipped because Debug was not stopped.' }
    try {
        Set-DeviceGlobalSetting 'stay_on_while_plugged_in' $awakeSetting
    } catch { $cleanupErrors += $_.Exception.Message }
    if ($cold -and @(([string]$accessibility.EnabledServices -split ':') | Where-Object { $_ -ceq 'neth.iecal.curbox.debug/neth.iecal.curbox.services.AppBlockerService' }).Count -eq 1) {
        try { Start-TestApp -PackageName 'neth.iecal.curbox.debug' | Out-Null } catch { $cleanupErrors += $_.Exception.Message }
    }
    try { Restore-DeviceAccessibilitySettings -AccessibilitySettings $accessibility } catch { $cleanupErrors += $_.Exception.Message }
    try { Invoke-TestDeviceShell -Command "am force-stop $TargetPackage" } catch { $cleanupErrors += $_.Exception.Message }
    try { Invoke-TestDeviceShell -Command 'input keyevent 3' } catch { $cleanupErrors += $_.Exception.Message }
    if ($cleanupErrors.Count -eq 0 -and $backupReady) { Remove-Item -LiteralPath $backup -Force }
    if (Test-Path -LiteralPath $seed) { Remove-Item -LiteralPath $seed -Force }
    if ($cleanupErrors.Count) { throw "Cleanup failed; settings backup: $backup; private fake backup ID: $fakeBackup. $($cleanupErrors -join '; ')" }
}
