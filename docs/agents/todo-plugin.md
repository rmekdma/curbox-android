# Todo plugin verification

The default build is fake: both app processes answer from synthetic Todo data. Use it for every test and device check. Never call the real Todo API or use real credentials to verify a change.

- `-PlearningReal=true` selects the real HTTP composition. Gradle rejects test tasks in that mode. Use it only when the user asks for a real build.
- Fixtures come from a shell guarded provider in `todo-plugin/src/learningFakeDebug/`. A report entry can refuse the session with `"failure":"AUTHENTICATION"` and answer late with `"delayMillis"` (up to 60000).
- A fixture answer shows that the Android side works. It does not show that the real server accepts the request.

## Device check

`todo-plugin/device-tests/test-device-learning-monitor.ps1` changes fake learning data and does not put it back. The settings backup of the other device tests does not cover learning accounts or registrations. Run it only on a dedicated test device.

1. Install the fake debug APK and the API tester, and enable Curbox accessibility.
2. Remove existing learning registrations. Set the Math goal to 5 and the check interval to 1 minute.
3. Pass `-LearningApkPath`, `-ExpectedApkSha256` and `-BuildToolsDirectory`. The script stops if the installed APK differs.

`device-tests/run-all-device-tests.ps1` skips this test unless it gets the same values, with `-TargetApkPath` for the APK.

The script reads notification fields. Sound, heads up display, reboot and other Android versions need a person to look. Record the Android version and what was seen.
