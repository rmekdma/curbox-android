# Curbox agent guide

Curbox is an Android screen time manager. One accessibility service blocks apps, short videos, keywords, and selected UI elements.

This file applies to the whole repository. Preserve more specific instructions if a nested `AGENTS.md` is added later.

## Start here

- Modules: `:app`, `:apitester` (sample client for Curbox AIDL API), `:plugin-contract` (host/plugin contract), and `:todo-plugin` (learning UI and monitoring).
- Language and UI: Kotlin, classic Views, Fragments, and ViewBinding.
- Prefer the smallest change that follows the nearest existing implementation.
- Readability is more important than cleverness. Follow the style of each file you touch.
- Ask before making an architectural change or updating Room entities (migrations are destructive).
- Preserve unrelated work in the repository. Do not rewrite nearby code unless the task requires it.
- Add comments only when they explain behavior the code itself cannot express.

## Working sequence

1. Read the affected class and the closest similar feature before editing.
2. Trace all relevant process, flavor, persistence, and lifecycle boundaries.
3. Make the narrowest complete change. Reuse current patterns and dependencies.
4. Check every entry point, refresh path, cleanup path, and optional feature gate.
5. Run the most focused useful verification, then broader flavor builds when the change can affect them.
6. Report what changed, which checks ran, and any checks that could not run.

## Nonnegotiable invariants

### Accessibility service safety

`services/AppBlockerService.kt` must never crash because an individual feature fails.

- Keep feature calls inside the service's existing error containment boundaries.
- Log nonfatal failures through `CrashLogger.logNonFatalError` and swallow them.
- In coroutine workers, rethrow `CancellationException`; do not report it as a crash.
- Wire every new feature through its complete lifecycle: setup, receivers, event handling, and cleanup.

Never traverse accessibility node trees directly in `onAccessibilityEvent`.

- Cheap work such as app blocking, grayscale, focus mode, and lightweight tracking may run inline.
- Node walking belongs in the background worker fed by `Channel.CONFLATED`.
- Copy queued events with `AccessibilityEvent.obtain(event)`.
- Recycle every copied event in all paths, including failed sends, dropped events, exceptions, and shutdown.

### Multiple processes

The app runs in three processes:

| Process | Main component |
| --- | --- |
| Main | UI and `Curbox` application initialization guarded by `isMainProcess()` |
| `:app_blocker_service` | `AppBlockerService` |
| `:crash_handler` | `CrashLogActivity` |

Consequences:

- Do not assume initialization guarded by `Curbox.isMainProcess()` ran in the service process.
- UI to service configuration updates use broadcasts unless that feature already collects the settings flow. Follow the feature's existing pattern.

### Settings compatibility and delay

`data/models/Settings.kt` is serialized as JSON with Gson.

- Every field must have a default value so older stored JSON still loads. Do not rename fields casually.
- Add a setting through `Settings`, an `updateX()` method in `DataStoreManager`, the UI, and the feature's refresh path.
- Restriction settings are gated by the settings change delay (`PendingSettingsChange`). Weakening a restriction is delayed; stricter changes apply immediately. Add a new gated field to `GatedSettingsField` first. The build then fails at the four places that must handle it, but not all at once, so build again after each fix. In `RestrictionComparator.isSameOrStricter`, decide which changes weaken the restriction.
- The compiler does not check that the new `updateX()` in `DataStoreManager` goes through the delay gate. Check that by hand.

### Room data

Room uses `fallbackToDestructiveMigration()`. Any entity change requires a database version bump in `data/db/AppDatabase.kt` and wipes local user data on upgrade. Get direction before implementing a schema change.

### Build variants

Keep optional behavior gated by its `BuildConfig` flag at every entry point (UI, service lifecycle, manifests, API responses).

## UI and product copy

- Use ViewBinding and existing Fragment transactions.
- Use Material defaults and dynamic colors. Keep the visual style calm, minimal, and easy to scan.
- Coolvetica is for strong onboarding typography. Inter is the normal app font.
- Put all user-facing text in the module's `strings.xml`. Lint catches a literal only in `:app` layouts and `setText`, not in toasts, dialogs, or `:todo-plugin`.
- Write for a nontechnical reader at about a sixth grade level. Short, concrete sentences.

## Build and verification

Use the check that matches the change. Documentation-only changes do not need a Gradle build.
Use debug builds for development. Build release APKs only when the user explicitly requests them.

```bash
./gradlew testFullDebugUnitTest
./gradlew detekt
./gradlew :app:lintFullDebug
./gradlew assembleFullDebug
./gradlew installAndGrantAccessibilityFullDebug
```

- Build full after changing shared source, source sets, manifests, BuildConfig gates, or optional feature wiring.
- The JVM suite has no Robolectric. Behavior that goes through a main `Handler`, a system service, or the accessibility service needs an instrumented test on a device.
- `detekt` fails on a new finding. Findings from before it was added are in `config/detekt/baseline.xml`; fix a new one instead of adding it there.
- Use the install task only when an emulator or device is available (installs, grants accessibility through adb, and launches Debug Curbox).
- `:app:lintFullDebug` takes about 5 minutes. Run it after changing layouts, strings, manifests, or Android API use. New errors fail it; findings from before are in `app/lint-baseline.xml`.
- If a relevant check cannot run, say why in the handoff.

### Windows and PowerShell environment

```powershell
$env:JAVA_HOME = 'C:\Users\DELL\.jdks\jbr-21.0.11'
& "$env:JAVA_HOME\bin\java.exe" -version
.\gradlew.bat testFullDebugUnitTest
```

- Run commands directly in the shell. Do not wrap commands in `powershell -Command "<command>"`.
- If a path contains whitespace, quote the path and invoke it with `&` (e.g. `& "$env:JAVA_HOME\bin\java.exe" -version`).
- On Windows PowerShell, execute Gradle tasks using `.\gradlew.bat <task>`.
- Build output paths exceed the Windows limit. Remove a worktree with `git -c core.longpaths=true worktree remove <path>`.

## Context-specific guides

Consult these targeted guides when working in corresponding areas:

| Situation | Guide |
| --- | --- |
| Changing a decision that looks odd, or proposing a different design | [`docs/adr/`](docs/adr/) has the reasons and the approaches already dropped |
| Adding a blocker, tracker, browser or reel app mod, or changing service protection | [`docs/agents/service-features.md`](docs/agents/service-features.md) |
| Testing or verifying the Todo plugin | [`docs/agents/todo-plugin.md`](docs/agents/todo-plugin.md) |
| Changing sync tables, cleanup, or push setup | [`docs/agents/sync.md`](docs/agents/sync.md) |
| Building, signing or publishing a release APK | [`docs/agents/release.md`](docs/agents/release.md) |
| Changing app rule setup, the settings collector, refresh triggers, or the guardian gate | [`formal-app-rule-ready` skill](.claude/skills/formal-app-rule-ready/SKILL.md) (TLA+ checks) |
| Changing Todo automatic login (`RecoveringTodoApi`, the auth fields in `StoredLearning`) | [`formal-todo-login` skill](.claude/skills/formal-todo-login/SKILL.md) (TLA+ checks) |
| Continuing earlier work, when the untracked `.scratch/` exists in the main checkout | `.scratch/AGENTS.md` |
| Running or authoring ADB-based device automation and Pester tests | [`device-tests/AGENTS.md`](device-tests/AGENTS.md) |
| Changing the exported AIDL API | [`apitester/README.md`](apitester/README.md) is the guide for client apps |
| Contributor workflows, translations, and repository conventions | [`CONTRIBUTING.md`](CONTRIBUTING.md) |

When a decision changes, write a new ADR with the old approach under Considered Options, and delete the old one. An ADR holds the reason, not what the code does.
