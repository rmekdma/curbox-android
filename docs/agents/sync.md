# Sync backend

What the Android code does not show about multi device sync.

- The backend is not in this repository. Its SQL migrations are applied to Supabase separately, and an Android build never runs them. A change to a table or a cleanup rule needs both sides.
- `google-services.json` and the Google Services Gradle plugin are left out. `FcmConfig` holds the values and the app starts Firebase itself, so do not add the plugin to fix a push problem.
