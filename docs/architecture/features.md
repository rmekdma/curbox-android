# Feature subsystem map and service architecture

Architecture details for Curbox accessibility features, tracking, and service protection.

## Accessibility host (`AppBlockerService`)

`services/AppBlockerService.kt` hosts all blockers, trackers, and anti-stimulants. It extends `services/BaseBlockingService.kt`, which manages the foreground notification, heartbeat, global actions, and delay evaluation.

### Feature lifecycle pattern

1. Instantiate the feature as a field in `AppBlockerService`.
2. Initialize it in `onServiceConnected()`.
3. Register broadcast receivers after setup.
4. Execute lightweight checks directly in `onAccessibilityEvent`; send node-walking work to the background worker (`Channel.CONFLATED`).
5. Unregister receivers and release resources in `onDestroy()`.

Broadcast actions use companion constants (e.g. `ReelBlocker.INTENT_ACTION_REFRESH_REEL_BLOCKER`). Settings screens write to `DataStoreManager` before dispatching the refresh broadcast.

## Feature locations

- `blockers/AppRuleBlocker.kt`: App limits through app rules. See [app-rule-enforcement.md](app-rule-enforcement.md).
- `blockers/ReelBlocker.kt`: Instagram reels, YouTube shorts, and Facebook reels. Runs in the background worker, and again each time `ReelUsageTracker` saves the time of an open video, because a repeating video sends no events.
- `blockers/KeywordBlocker.kt`: Blocks keywords based on website observations from `WebsiteUsageTracker`; does not scan screen text. Unsupported browser checks run in the background worker.
- `blockers/FocusModeBlocker.kt`: Temporary app and keyword blocking during focus sessions.
- `blockers/BrowserBlocker.kt` & `blockers/AntiUninstallBlocker.kt`: Browser navigation restrictions and device admin protection.
- `blockers/uihider/`: Overlay-based UI hiding and script language parser. Scripts run on the window of the focused app, or else of an app beside it, and the overlays stay until that app leaves the screen. Node picking uses `services/NodePickerService`.
- `trackers/`: App usage, website usage, and short video counts. `WebsiteUsageTracker` includes a 15-second heartbeat for browsers lacking URL change events. An event from another app does not end site or short video time by itself; `BaseBlockingService.hasLeft` decides from the windows on screen, so the other half of a split screen still counts and picture in picture does not. A site or short video beside the focused app is closed with Home, not Back. A focus session sends away a blocked app or site that is already on screen when it starts or blocks more. It also closes the picture in picture window of a blocked app, which Home leaves playing.
- `anti_stimulants/`: `AutoDnd`, `GrayScaleFilter`, and `MindfulMessage`. DND state requests are aggregated via `AppBlockerService.syncDndState()`. `GrayScaleFilter` and `MindfulMessage` learn the app in front from `services/FrontApp.kt`, not from the package of an event.
- `hardcoded/`: View IDs and per-app configuration for reel apps and browsers. Never inline view IDs in feature code.
- `api/`: Exported AIDL service, user approval flows, and auth storage. See `docs/CURBOX_API.md` and `:apitester`.
- Plugins: bundled feature implementation and its host contract. See the [Todo plugin spec](../spec/todo-plugin.md) for behavior and the [plugin guide](../../todo-plugin/docs/learning.md) for integration.

## User-facing blocking screens

User-facing lock screens route through `ui/activity/WarningActivity` with the corresponding `Constants.WARNING_SCREEN_MODE_*` value. App rule denials are the exception: they do not use a lock screen. The block overlay (below) covers the app, `BaseBlockingService.pressHome` sends it to the background, and the guardian screen opens after a fixed delay. Direct grants, accumulated approvals, and rule skips share the same service confirmation flow. The service offers an allowed result with its current policy identity; the approval Activity checks that identity against current settings and its own foreground state before launching the target app. A stale offer returns to read-only service reevaluation. `GuardianApprovalCoordinator` knows a screen only after the Activity reports OPENED; there is no launching state or acknowledgement deadline. For a denial, `BlockOverlayCoordinator` starts the flow itself when it covers a newly denied app, with no tap (started through `AppRuleBlocker.openGuardianScreenFromOverlay`). It sends Home first (`BaseBlockingService.pressHome`), which stops the app's sound, and starts the screen after a fixed `BlockOverlayCoordinator.OPEN_DELAY_MS` (300ms); no window read shortens the wait; the pending start is single, and `clear()`, screen off, keyguard, an allowed verdict, and service destroy cancel it. The cover lifting after Home does not cancel it. One denial starts one screen until the cover lifts, even if late outcomes still list the app; a child reopening the denied app after that gets Home and the screen again. Starting over the covered app made the app relaunch itself and kill the screen. The start does not reserve a coordinator owner and the cover never waits for OPENED: the cover lifts only by its normal window rule once the guardian screen hides the app, and it covers again at the next deny verdict if the app is back in front.

## Block overlay

When an app rule denies the foreground app, `AppRuleBlocker` also covers that app's window with the block overlay: one `TYPE_ACCESSIBILITY_OVERLAY` window per denied app, no task. `domain/apprules/BlockOverlayCoordinator` decides cover and lift from each enforcement outcome's `windowView`; `ui/overlay/BlockOverlayWindowManager` owns the Android windows. Cover and lift rules are in [app-rule-enforcement.md](app-rule-enforcement.md) section 5. Failures go to `CrashLogger.logNonFatalError` and are swallowed.

## Service protection

`ServiceWatchdogJob`, `utils/ServiceProtectionManager`, `receivers/BootReceiver`, and the `BaseBlockingService` heartbeat keep the accessibility service active. The watchdog only sees whether the accessibility setting is on. It does not notice a service that stopped while the setting stayed on. `appBlockerLastAliveMs` is an unused field of older versions. It stays because the stored format is unchanged. Anti-uninstall UI lives in `ui/fragments/main/reducers/advanced/`.
