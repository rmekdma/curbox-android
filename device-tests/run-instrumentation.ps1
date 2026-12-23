param(
    [string]$DeviceId = '', [string]$TargetApkPath = '', [string]$ExpectedApkSha256 = '',
    [string]$BuildToolsDirectory = '',
    [string]$InstrumentationApkPath = '', [string]$InstrumentationApkSha256 = ''
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/lib/device-test-common.ps1"
. "$PSScriptRoot/lib/broken-settings-screens.ps1"

function Assert-InstrumentationApk([string]$ApkPath, [string]$ExpectedHash, [string]$BuildToolsDirectory) {
    if (-not (Test-Path -LiteralPath $ApkPath -PathType Leaf) -or (Get-FileHash -LiteralPath $ApkPath -Algorithm SHA256).Hash -ne $ExpectedHash) { throw 'Instrumentation APK hash mismatch.' }
    $signer = Join-Path $BuildToolsDirectory 'apksigner.bat'
    $previous = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $output = (& $signer verify --print-certs $ApkPath 2>$null | Out-String)
        $exitCode = $LASTEXITCODE
    } finally { $ErrorActionPreference = $previous }
    if ($exitCode -ne 0 -or $output -notmatch 'Signer #1 certificate SHA-256 digest: ([a-fA-F0-9]{64})' -or $Matches[1] -ne '2429a67995d6e0a03312ff8f67d7df53c40dbdeb86e454d62f87d8e8243e4c6a') { throw 'Instrumentation APK signer mismatch.' }
}

function Assert-TargetApk([string]$ApkPath, [string]$ExpectedHash, [string]$BuildToolsDirectory) {
    $verifiers = @(Get-ChildItem -Path (Join-Path $PSScriptRoot '..') -Directory | ForEach-Object {
        Get-Item -LiteralPath (Join-Path $_.FullName 'device-tests/instrumentation-apk-verifier.ps1') -ErrorAction SilentlyContinue
    } | Sort-Object FullName)
    if ($verifiers.Count -eq 0) { throw 'No target APK verifier is configured.' }
    foreach ($verifier in $verifiers) {
        & $verifier.FullName -ApkPath $ApkPath -ExpectedHash $ExpectedHash -BuildToolsDirectory $BuildToolsDirectory
    }
}

function Invoke-CurboxInstrumentation {
    param(
        [string]$DeviceId, [string]$TargetApkPath, [string]$ExpectedApkSha256,
        [string]$BuildToolsDirectory, [string]$InstrumentationApkPath, [string]$InstrumentationApkSha256
    )
    foreach ($value in @($DeviceId, $TargetApkPath, $ExpectedApkSha256, $BuildToolsDirectory, $InstrumentationApkPath, $InstrumentationApkSha256)) {
        if ([string]::IsNullOrWhiteSpace($value)) { throw 'Device and target debug APK identity are required.' }
    }
    if ($DeviceId -notmatch '^[A-Za-z0-9._:-]+$' -or $ExpectedApkSha256 -notmatch '^[a-fA-F0-9]{64}$' -or $InstrumentationApkSha256 -notmatch '^[a-fA-F0-9]{64}$') { throw 'Invalid device or APK identity.' }
    $previousSerial = $env:ANDROID_SERIAL
    try {
        $env:ANDROID_SERIAL = $DeviceId
        Assert-AdbDevice
        $serial = (Get-TestDeviceShellOutput -Command 'getprop ro.serialno').Trim()
        if ($serial -cne $DeviceId) { throw 'Selected device serial does not match.' }
        $enabledServices = Get-DeviceSecureSetting -Name 'enabled_accessibility_services'
        if ([string]::IsNullOrWhiteSpace($enabledServices)) { throw 'Cannot read enabled accessibility services.' }
        if ($enabledServices -match '(?i)neth\.iecal\.curbox\.debug/') { throw 'Disable the Curbox accessibility service before instrumentation.' }
        Assert-TargetApk $TargetApkPath $ExpectedApkSha256 $BuildToolsDirectory
        Assert-InstrumentationApk $InstrumentationApkPath $InstrumentationApkSha256 $BuildToolsDirectory
        $installed = Get-TestDeviceShellOutput -Command 'pm path neth.iecal.curbox.debug.test'
        if ($installed -notmatch '^package:(/data/app/[A-Za-z0-9_./~=-]+/base\.apk)$') { throw 'Cannot identify installed instrumentation APK.' }
        $installedHash = Get-TestDeviceShellOutput -Command "sha256sum $($Matches[1])"
        if ($installedHash -notmatch '^([a-fA-F0-9]{64})\s' -or $Matches[1] -ne $InstrumentationApkSha256) { throw 'Installed instrumentation APK hash mismatch.' }
        # An interrupted earlier run can leave a broken settings.json that would fail the suite.
        if (Restore-DeviceSettingsBackup) { Write-Host 'Restored settings.json from the backup of an earlier run.' }
        $runner = 'neth.iecal.curbox.debug.test/neth.iecal.curbox.testing.CurboxTestRunner'
        $output = Get-TestDeviceShellOutput -Command "am instrument -w -r $runner"
        Write-Output $output
        $skipped = @(Get-InstrumentationSkippedTests $output)
        Write-Output "Skipped: $($skipped.Count)"
        $skipped | ForEach-Object { Write-Output "  $_" }
        if ($output -notmatch '(?m)^OK \([1-9][0-9]* tests?\)' -or $output -match '(?m)^(FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED)') { throw 'Instrumentation did not report success.' }
        Invoke-BrokenSettingsScreens
    } finally { $env:ANDROID_SERIAL = $previousSerial }
}
if ($MyInvocation.InvocationName -ne '.') { Invoke-CurboxInstrumentation @PSBoundParameters }
