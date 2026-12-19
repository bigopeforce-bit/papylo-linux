# HOME launcher changes

This build adds Android HOME launcher behavior to the existing papylo-linux launcher (`MainActivity` remains the single launcher activity).

## What was added
- Manifest launcher intents/categories for HOME/default launcher (`MAIN` + `HOME` + `DEFAULT`, with `LAUNCHER` retained).
- Package visibility for launchable device apps (`QUERY_ALL_PACKAGES` plus launcher `<queries>`), uninstall requests (`REQUEST_DELETE_PACKAGES`), and wallpaper picker support (`SET_WALLPAPER`).
- Android device app model/discovery in `container/AndroidApps.kt`:
  - lists launchable activities (including work profiles via `LauncherApps` when available)
  - listens for package add/remove/change/replace
  - loads/caches app icons
  - launches apps, opens app info, requests uninstall
  - invalidates cached icons when packages change
- Launcher UI/state integration:
  - Android apps appear in `All` and `Phone apps` tabs
  - search includes Android apps
  - Android apps can be launched, hidden, unhidden (from search), opened in App info, or uninstalled
  - Linux app search results also unhide a hidden app when launched
  - side menu has “Set as default launcher” / default status and “Wallpaper”
- HOME behavior:
  - `singleTask` main activity
  - HOME reselect returns to Apps tab and clears search/edit state
  - Back at launcher root does not exit the home screen

## Notes / caveats
- Full Gradle build/compile verification was blocked in this environment by missing cached AGP/Kotlin plugin artifacts and local Gradle JVM/wrapper issues; run `./gradlew :app:assembleDebug` on a normal Android build machine.
- `QUERY_ALL_PACKAGES` is appropriate for a launcher but needs Play policy justification for Play distribution.
- Smoke test on device after build: set default HOME, Home reselect, root Back behavior, wallpaper, Android app launch/hide/unhide/uninstall/app-info, work-profile visibility (if present), and existing Linux app flows.
