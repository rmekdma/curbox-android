# Instrumentation runs

`run-instrumentation.ps1` runs the instrumentation suite. Install the fake fullDebug target and its matching instrumentation APK first. Disable the Debug Curbox accessibility service before running the suite; the script checks this precondition and does not change or restore accessibility settings. Use a dedicated test device. The script checks the selected device serial, target fake debug identity, both APK hashes and debug signer, and the installed APK hashes. It does not build or install APKs.

```powershell
$params = @{
    DeviceId = '<adb serial>'
    TargetApkPath = '<fake fullDebug APK path>'
    ExpectedApkSha256 = '<target APK SHA256>'
    InstrumentationApkPath = '<instrumentation APK path>'
    InstrumentationApkSha256 = '<instrumentation APK SHA256>'
    BuildToolsDirectory = '<Android SDK build-tools directory>'
}
.\device-tests\run-instrumentation.ps1 @params
```

The script runs every instrumentation test with a plain `am instrument` call. The existing `run-all-device-tests.ps1` remains the separate ADB device scenario suite.
