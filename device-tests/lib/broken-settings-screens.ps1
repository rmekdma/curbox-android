# Runs SettingsUnreadableScreensTest over a settings.json that cannot be read.
# Dot-source device-test-common.ps1 first.
#
# The backup stays on the device so no host encoding can change its bytes, and so the next run finds
# it after a run that never reached its cleanup.
. "$PSScriptRoot/instrumentation-results.ps1"

$script:BrokenSettingsPackage = 'neth.iecal.curbox.debug'
$script:BrokenSettingsFile = 'files/datastore/settings.json'
$script:BrokenSettingsBackup = 'files/e2e-settings-backup.json'
$script:BrokenSettingsStopTimeoutSeconds = 10
$script:BrokenSettingsContent = '{"todoAwardLedger":5}'
$script:BrokenSettingsRunner = 'neth.iecal.curbox.debug.test/neth.iecal.curbox.testing.CurboxTestRunner'
$script:BrokenSettingsClass = 'neth.iecal.curbox.ui.activity.SettingsUnreadableScreensTest'
$script:BrokenSettingsMethods = @(
    'mainScreenShowsNoContentUntilTheFileCanBeReadAgain',
    'mainScreenRecreatedAfterTheFileIsFixedOpensTheTabs',
    'approvalScreenOffersNoApprovalAndSaysWhy',
    'appPickerClosesInsteadOfCrashing'
)

function Get-DeviceAppFileSha256([string]$Path) {
    $output = Get-TestDeviceShellOutput -Command "run-as $script:BrokenSettingsPackage sha256sum $Path"
    if ($output -notmatch '^([a-fA-F0-9]{64})\s') { throw "Cannot hash $Path on the device: $output" }
    return $Matches[1].ToLowerInvariant()
}

# Ends the Curbox processes so none can hold or rewrite settings.json, and throws with $IfStillRunning
# when one survives. Uses `am kill`, not force-stop, which leaves the package dropping broadcasts.
function Stop-BrokenSettingsApp([string]$IfStillRunning) {
    $package = $script:BrokenSettingsPackage
    Invoke-TestDeviceShell -Command 'input keyevent 3'
    $deadline = (Get-Date).AddSeconds($script:BrokenSettingsStopTimeoutSeconds)
    while ($true) {
        Invoke-TestDeviceShell -Command "am kill $package"
        # The marker tells "no process" apart from a lost device, which also prints nothing.
        $output = Get-TestDeviceShellOutput -Command "pidof $package ${package}:app_blocker_service ${package}:crash_handler; echo pidof-done"
        if ($output.Trim() -ceq 'pidof-done') { return }
        if ((Get-Date) -ge $deadline) { throw "Curbox is still running (pidof: '$($output.Trim())'). $IfStillRunning" }
        Start-Sleep -Milliseconds 500
    }
}

# Puts a leftover or current backup back over settings.json and removes it only after the bytes
# match. Returns $false when there is no backup.
function Restore-DeviceSettingsBackup {
    $package = $script:BrokenSettingsPackage
    $listing = @((Get-TestDeviceShellOutput -Command "run-as $package ls files") -split '\s+')
    # A failed listing must not read as "no backup": the next step would back up a broken file.
    if ($listing -notcontains 'datastore') { throw "Cannot list the app files of $package." }
    if ($listing -notcontains (Split-Path $script:BrokenSettingsBackup -Leaf)) { return $false }
    $rerun = "The backup is kept at $script:BrokenSettingsBackup. Run run-broken-settings-screens.ps1 again to restore it."
    # A test that is still running on the device can write the file after the copy.
    Stop-BrokenSettingsApp "settings.json was not restored. $rerun"
    Invoke-TestDeviceShell -Command "run-as $package cp $script:BrokenSettingsBackup $script:BrokenSettingsFile"
    Invoke-TestDeviceShell -Command "run-as $package chmod 660 $script:BrokenSettingsFile"
    if ((Get-DeviceAppFileSha256 $script:BrokenSettingsFile) -ne (Get-DeviceAppFileSha256 $script:BrokenSettingsBackup)) {
        throw "settings.json differs from the backup. $rerun"
    }
    Invoke-TestDeviceShell -Command "run-as $package rm $script:BrokenSettingsBackup"
    return $true
}

# Call only when no backup exists. The final name appears only for a copy that matched the original.
function Backup-DeviceSettingsOnDevice {
    $package = $script:BrokenSettingsPackage
    $partial = "$script:BrokenSettingsBackup.partial"
    Stop-BrokenSettingsApp 'settings.json was not changed.'
    $original = Get-DeviceAppFileSha256 $script:BrokenSettingsFile
    # SHA-256 of no bytes.
    if ($original -eq 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855') { throw 'settings.json is empty. Open the app once first.' }
    Invoke-TestDeviceShell -Command "run-as $package cp $script:BrokenSettingsFile $partial"
    if ((Get-DeviceAppFileSha256 $partial) -ne $original) { throw 'The settings backup does not match settings.json.' }
    Invoke-TestDeviceShell -Command "run-as $package mv $partial $script:BrokenSettingsBackup"
}

function Set-DeviceBrokenSettings {
    Stop-BrokenSettingsApp 'settings.json was not broken for the next test.'
    $remote = '/data/local/tmp/e2e-broken-settings.json'
    Push-TempStringToDevice -Content $script:BrokenSettingsContent -RemotePath $remote
    Invoke-TestDeviceShell -Command "run-as $script:BrokenSettingsPackage cp $remote $script:BrokenSettingsFile"
    Invoke-TestDeviceShell -Command "rm -f $remote"
}

# Runs every method in its own instrumentation process, restores settings.json, and throws unless
# each method passed. A skipped method is a failure here.
function Invoke-BrokenSettingsScreens {
    $enabled = Get-DeviceSecureSetting -Name 'enabled_accessibility_services'
    if ([string]::IsNullOrWhiteSpace($enabled)) {
        # The marker tells an empty list apart from a lost device, which also prints nothing.
        $output = Get-TestDeviceShellOutput -Command 'settings get secure enabled_accessibility_services; echo services-read'
        if ($output.Trim() -cne 'services-read') { throw 'Cannot read enabled accessibility services.' }
    }
    if ($enabled -match '(?i)neth\.iecal\.curbox\.debug/') { throw 'Disable the Curbox accessibility service before instrumentation.' }
    if ((Get-TestDeviceShellOutput -Command "pm path $script:BrokenSettingsPackage.test") -notmatch '^package:') {
        throw 'Install the debug instrumentation APK first.'
    }
    if (Restore-DeviceSettingsBackup) { Write-Host 'Restored settings.json from the backup of an earlier run.' }
    Backup-DeviceSettingsOnDevice

    $failed = @()
    try {
        foreach ($method in $script:BrokenSettingsMethods) {
            # Again for each method: the main screen methods overwrite the file with {}.
            Set-DeviceBrokenSettings
            $name = "$script:BrokenSettingsClass#$method"
            $output = Get-TestDeviceShellOutput -Command "am instrument -w -r -e brokenSettings true -e class $name $script:BrokenSettingsRunner"
            $results = @(Get-InstrumentationResults $output)
            if ($results.Count -eq 1 -and $results[0].Name -ceq $name -and $results[0].Code -eq 0 -and $output -match '(?m)^OK \(1 test\)') {
                Write-Host "PASS $method"
            } else {
                $codes = ($results | ForEach-Object { $_.Code }) -join ','
                Write-Host "FAIL $method (status codes: '$codes')"
                Write-Host $output
                $failed += $method
            }
        }
    } finally {
        if (-not (Restore-DeviceSettingsBackup)) {
            throw "The backup $script:BrokenSettingsBackup is gone, so settings.json was not restored."
        }
    }
    $total = $script:BrokenSettingsMethods.Count
    Write-Host "Broken settings screens: $($total - $failed.Count) passed, $($failed.Count) failed."
    if ($failed.Count -gt 0) { throw "Broken settings screen tests did not pass: $($failed -join ', ')" }
}
