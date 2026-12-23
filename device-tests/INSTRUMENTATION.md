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

The script runs every instrumentation test with a plain `am instrument` call. It prints the number and names of the skipped tests, because the `OK (n tests)` line counts them as run. After the suite passes, it runs the broken settings screens below. The existing `run-all-device-tests.ps1` remains the separate ADB device scenario suite.

## Broken settings screens

`SettingsUnreadableScreensTest` skips in the full run, because `settings.json` must be broken before the test process starts. This command runs each of its methods in a new process over a broken file. Install the debug app and its instrumentation APK, open the app once, and disable the Debug Curbox accessibility service first.

```powershell
.\device-tests\run-broken-settings-screens.ps1 -DeviceId '<adb serial>'
```

The original file is copied to `files/e2e-settings-backup.json` inside the app and is restored byte for byte. If a run is cut off, run the command again. It restores the leftover backup before anything else. Do not clear the app data while that backup exists.
