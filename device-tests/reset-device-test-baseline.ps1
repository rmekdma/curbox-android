<#
.SYNOPSIS
    Resets Curbox's test-relevant settings to a clean state before running one device test script.
.DESCRIPTION
    run-all-device-tests.ps1 does this itself. Run this first when you start a single script on a
    device that an aborted run may have left dirty (stored guardian password, leftover test rules).
#>
param([string]$DeviceId = "")
$ErrorActionPreference = "Stop"
. "$PSScriptRoot/lib/device-test-common.ps1"
if ($DeviceId) { $env:ANDROID_SERIAL = $DeviceId }
Assert-AdbDevice
Reset-DeviceTestBaseline
Write-Host "Device test baseline is clean." -ForegroundColor Green
