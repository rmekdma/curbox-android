# Checks that the screens survive a settings.json that cannot be read. See INSTRUMENTATION.md.
param([string]$DeviceId = '')
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/lib/device-test-common.ps1"
. "$PSScriptRoot/lib/broken-settings-screens.ps1"

$previousSerial = $env:ANDROID_SERIAL
try {
    if ($DeviceId) { $env:ANDROID_SERIAL = $DeviceId }
    Assert-AdbDevice
    Invoke-BrokenSettingsScreens
} finally { $env:ANDROID_SERIAL = $previousSerial }
