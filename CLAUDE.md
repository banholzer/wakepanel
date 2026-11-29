# WakePanel

Android kiosk browser for wall tablets showing Home Assistant; the display
wakes on presence (front camera, light sensor) and sleeps when idle.
Open source, AGPL-3.0-only + CLA + commercial dual licensing (see
COMMERCIAL.md, CLA.md). Package `de.patrick_banholzer.wakepanel` (debug: `.debug`).
First target device: Samsung Galaxy Tab S6 Lite. Repo docs are in English;
talk to the user in German.

## Layout

- `motion/` pure Kotlin detector + camera simulation (no Android). Detector
  changes need a scenario in `sim/Scenarios.kt` and `ScenarioTest`.
- `app/` Android app; `src/debug/` holds the adb control receiver.
- `docs/architecture.md`, `docs/testing.md`, `docs/hardware-checklist.md`.
- `tools/panel.sh` adb helper; `tools/mock-dashboard/` test page.

## Build environment

- JDK 17+ (21 recommended), e.g. via `org.gradle.java.home` in
  `~/.gradle/gradle.properties`.
- Android SDK: `~/Android/Sdk` (`local.properties`, not committed).
  compileSdk 37.2 (current Compose needs it), targetSdk 36, minSdk 26.
- Emulator AVD `wp34` (API 34 google_apis, 1920x1200, 2 GB RAM, emulated
  front camera). Start it as a background task, never with `&` (the shell
  kills it). 3 GB / 2560x1600 got OOM-killed: run `./gradlew --stop` after
  builds while the emulator runs.
- Never `pkill -f` with a pattern that also appears in your own command line.

## Commands

```sh
./gradlew :motion:test                    # detector + simulation report (motion/build/sim)
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease
# instrumented tests: see docs/testing.md (install APKs, am instrument)
```

## Gotchas found so far

- `android:lockTaskMode="if_whitelisted"` auto-locks allowlisted apps; do not
  use it. The package is allowlisted only while the kiosk setting is on.
- Force-stopping the app while in lock task can leave `LOCKED` without a task;
  reboot the emulator.
- CameraX image timestamps do not match `SENSOR_TIMESTAMP`; exposure uses the
  newest capture result.
- A touch on the dark panel must be swallowed before waking (waking hides the
  overlay synchronously).
- `adb shell ... --es key ""` drops the empty value; the next flag becomes the value.
- Clearing the lock-task allowlist while the task is locked makes Android end
  the task (the panel closed when the kiosk was switched off). Leave lock task
  first (`KioskActivity` does).
- Self-update needs the same signing key: debug builds from one machine
  (`~/.android/debug.keystore`) update each other; CI builds cannot update them.
- Update source: `tools/updates.sh publish|serve|status` on the build machine, files in
  `~/wakepanel-updates/` (also served on port 8765 by the systemd user service
  `wakepanel-updates`). `~/.config/wakepanel/updates.env` sends publishes to
  GitHub Pages: public repo `banholzer/wakepanel-updates`, URL
  https://banholzer.github.io/wakepanel-updates/ (force-pushed, one commit).
  Panels follow `updateUrl` in `version.properties` to a new source.
- WebView follows the system font scale (text grows, HA's boxes do not):
  `textZoom = 100` is set on purpose.
- SwipeRefreshLayout records the gesture start only on an ACTION_DOWN it does
  not reject; the JS touch state arrives later, so `pageTakesPullDown` answers
  from native scroll only during the down event (`dispatchTouchDown`).
- Silent self-update without device owner needs
  `UPDATE_PACKAGES_WITHOUT_USER_ACTION` in the manifest plus "Install unknown
  apps"; the relaunch after it needs "Display over other apps" (otherwise
  `BAL_BLOCK`).

## Deploying to the test tablet

The test tablet pulls debug builds from GitHub Pages (Settings → Updates,
every 5 minutes, also while awake); the build machine publishes them there. After a change that builds and passes its
tests, run `tools/updates.sh publish debug` so it arrives there; say so in
the reply. Do not publish builds that fail tests.
