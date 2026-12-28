# Device test troubleshooting

Known causes of device test failures that come from device state rather than from Curbox code. Each entry gives the symptom, the measured cause, and the fix.

## A guardian password left on the device

**Symptom.** `test-device-guardian-extra-time.ps1` fails with `Grant of 15 minutes not found in DataStore settings!`. `test-device-guardian-skip-today.ps1` fails with `Target app was not unlocked / did not regain focus!`, and focus stays on `GuardianApprovalActivity`. Both fail the same way with or without a reboot, and the suite cleanup still reports `restored and verified`.

**Cause.** The stored Debug Curbox settings contain a `guardianAuthConfig` with a `passwordSalt` and `passwordVerifier`. The guardian scripts assume that no guardian password is set. They overwrite the app rule snapshot themselves, but they never touch the password. The suite cleanup restores the settings that were on the device when the run started, so a password that was already there survives every run.

The password got there when two device loops ran on the same device at once and were then aborted. Each script backs up the settings it finds at start. One loop backed up the other loop's in-progress test settings, and the abort skipped the restore. Rules, overrides, and rollover pools from the retry-supersede test were left behind too.

**Evidence (2026-12-10).** The same APK ran both scripts twice in each device state:

| Device state | Failures |
| --- | --- |
| Clean | 0 of 2 |
| Only the leftover `guardianAuthConfig` | 2 of 2, with the same first failing line as above |
| Only the leftover rules, overrides, and rollover pools | 0 of 2 |

The leftover rules did not break these two scripts. They did hide a mutant in `test-device-settings-collector.ps1`: the "blocking rule applied" stage passed on a build whose settings collector applied nothing, because the leftover rule already blocked the target app.

**Fix.** `run-all-device-tests.ps1` calls `Reset-DeviceTestBaseline` before it takes the suite backup. The function writes the defaults from `Settings.kt` to `guardianAuthConfig`, `appRuleSnapshot`, `appRuleOverrideState`, and `appRuleRolloverState`. It also drops pending `APP_RULES` changes. Then it reads the settings back and throws if anything remains. Before you run a single script on its own, clean the device yourself:

```powershell
.\device-tests\reset-device-test-baseline.ps1
```

**Prevention.**
- Run only one device loop at a time.
- After an aborted run, reset the baseline before the next run.
- The reset deletes the guardian password and every app rule. Run it only on a dedicated test device.

## App rules or focus mode start or end hours away from the device clock

**Symptom.** Time range, rollover, and reset scripts fail because the rule does not start at the minute the script waited for. A focus mode script finds that focus mode never starts, or that it lasts hours longer.

**Cause.** App rules and focus mode use the enforcement time, which follows elapsed time since boot, not the device clock ([ADR 0015](../docs/adr/0015-app-rules-ignore-clock-changes-within-one-boot.md)). The two differ after an aborted `test-device-clock-change.ps1`, which moves the saved base by 3 hours and puts it back at the end. They also differ when the device clock changed after boot, for example with `date -s`.

**Fix.** Stop Curbox, delete the saved base, and start it again. It then takes the device clock as the new base. A reboot does the same.

```powershell
adb shell am force-stop neth.iecal.curbox.debug
adb shell run-as neth.iecal.curbox.debug rm files/enforcement_clock
```

Force-stop turns the accessibility service off, so turn it on again after this.
