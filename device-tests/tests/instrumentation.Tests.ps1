. "$PSScriptRoot/../run-instrumentation.ps1"
Describe 'Instrumentation entrypoint' {
    BeforeEach {
        Mock Assert-AdbDevice {}
        Mock Assert-TargetApk {}
        Mock Assert-InstrumentationApk {}
        Mock Restore-DeviceSettingsBackup { $false }
        Mock Invoke-BrokenSettingsScreens {}
        Mock Get-DeviceSecureSetting { 'null' }
        Mock Get-TestDeviceShellOutput {
            param($Command)
            if ($Command -eq 'getprop ro.serialno') { 'serial' }
            elseif ($Command -like 'pm path*') { 'package:/data/app/test/base.apk' }
            elseif ($Command -like 'sha256sum*') { ('b' * 64) + '  /data/app/test/base.apk' }
            else { 'OK (128 tests)' }
        }
        $script:params = @{ DeviceId='serial'; TargetApkPath='fake.apk'; ExpectedApkSha256=('a' * 64); BuildToolsDirectory='tools'; InstrumentationApkPath='test.apk'; InstrumentationApkSha256=('b' * 64) }
    }
    It 'runs the full suite with no selector' {
        Invoke-CurboxInstrumentation @script:params
        Assert-MockCalled Assert-TargetApk -Times 1 -Scope It
        Assert-MockCalled Invoke-BrokenSettingsScreens -Times 1 -Scope It
        Assert-MockCalled Get-TestDeviceShellOutput -ParameterFilter { $Command -eq 'am instrument -w -r neth.iecal.curbox.debug.test/neth.iecal.curbox.testing.CurboxTestRunner' } -Times 1
    }
    It 'prints the skipped tests that the OK line counts as run' {
        $script:saved = [System.IO.File]::ReadAllText("$PSScriptRoot/fixtures/instrumentation-skipped.txt")
        Mock Get-TestDeviceShellOutput {
            param($Command)
            if ($Command -eq 'getprop ro.serialno') { 'serial' }
            elseif ($Command -like 'pm path*') { 'package:/data/app/test/base.apk' }
            elseif ($Command -like 'sha256sum*') { ('b' * 64) + '  /data/app/test/base.apk' }
            else { $script:saved }
        }
        $lines = @(Invoke-CurboxInstrumentation @script:params) -join "`n"
        $lines | Should Match 'Skipped: 4'
        $lines | Should Match '(?m)^  neth.iecal.curbox.ui.activity.SettingsUnreadableScreensTest#appPickerClosesInsteadOfCrashing$'
    }
    It 'fails when runner reports failure' {
        Mock Get-TestDeviceShellOutput {
            param($Command)
            if ($Command -eq 'getprop ro.serialno') { 'serial' }
            elseif ($Command -like 'pm path*') { 'package:/data/app/test/base.apk' }
            elseif ($Command -like 'sha256sum*') { ('b' * 64) + '  /data/app/test/base.apk' }
            else { 'FAILURES!!!' }
        }
        $failed = $false
        try { Invoke-CurboxInstrumentation @script:params } catch { $failed = $true }
        $failed | Should Be $true
    }
}

Describe 'Target APK verifier discovery' {
    It 'runs the plugin verifier and rejects a missing artifact before device access' {
        $message = ''
        try { Assert-TargetApk 'missing.apk' ('a' * 64) 'missing' } catch { $message = $_.Exception.Message }
        $message | Should Be 'Fake debug APK not found.'
    }
}
