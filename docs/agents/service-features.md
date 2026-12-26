# Service features

What the code does not tell you when you add or change a blocker, a tracker, or app and browser support.

## Blockers and trackers

`ServiceFeatureContainmentRatchetTest` names the helper in `services/FeatureScope.kt` that keeps a failing feature from ending the service process. It does not check two things:

- Wrap each round of a loop in `containFeatureStep`.
- Add synchronous setup and receiver registration as steps of `runContainedSteps` in `AppBlockerService`.

Take the app in front from the windows on screen (`services/FrontApp.kt`, `BaseBlockingService.hasLeft`), not from the package of an event. In split screen the other half also sends events.

## App and browser mods

- Browser: copy the closest entry in `hardcoded/BrowserUrlBarIds.kt` and change `packageName` and `displayUrlBarId`.
- Reel app: copy the original entry in `hardcoded/ReelAppConfig.kt`. Change the map key and also the package name passed to the script function, for example `youtubeScript("<mod package>")`. With only the key changed, the script looks for view ids of the original app.

## Service protection

`ServiceWatchdogJob` sees only whether the accessibility setting is on. It does not notice a service that stopped while the setting stayed on.
