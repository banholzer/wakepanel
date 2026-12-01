# WakePanel

Android kiosk browser for wall tablets showing Home Assistant; the display
wakes on presence (front camera, light sensor) and sleeps when idle.
Open source, AGPL-3.0-only + CLA + commercial dual licensing (see
COMMERCIAL.md, CLA.md). Package `de.patrick_banholzer.wakepanel` (debug: `.debug`).
Tested on a Samsung Galaxy Tab S6 Lite (Android 13, One UI 5.1.1). Repo docs are in English.

Machine- and person-specific notes (build machine, test tablet, update
source) belong in `CLAUDE.local.md`, which is not committed.

## Layout

- `motion/` pure Kotlin detector + camera simulation (no Android). Detector
  changes need a scenario in `sim/Scenarios.kt` and `ScenarioTest`.
- `app/` Android app; `src/debug/` holds the adb control receiver.
- `docs/architecture.md`, `docs/testing.md`, `docs/hardware-checklist.md`, `docs/home-assistant.md`,
  `docs/tablet-setup.md`.
- `tools/panel.sh` adb helper; `tools/updates.sh` update source;
  `tools/mock-dashboard/` test page.

## Build environment

- JDK 17+ (21 recommended); compileSdk 37.2 (current Compose needs it),
  targetSdk 36, minSdk 26. Android SDK path in `local.properties` (not committed).
- Emulator: a 1920x1200 tablet AVD with 2 GB RAM and an emulated front camera
  (docs/testing.md). Start it as a background task, never with `&` (the shell
  kills it). Larger AVDs got OOM-killed during builds: run `./gradlew --stop`
  after builds while the emulator runs.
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
- Update sources: `tools/updates.sh publish|serve|status`; optional GitHub
  Pages target via `~/.config/wakepanel/updates.env` (README, "Self-update").
  Panels follow `updateUrl` in `version.properties` to a new source.
  `WAKEPANEL_CONFIG=/dev/null WAKEPANEL_UPDATES=<dir>` publishes a test source
  without touching the real one.
- WebView follows the system font scale (text grows, HA's boxes do not):
  `textZoom = 100` is set on purpose.
- SwipeRefreshLayout records the gesture start only on an ACTION_DOWN it does
  not reject; the JS touch state arrives later, so `pageTakesPullDown` answers
  from native scroll only during the down event (`dispatchTouchDown`).
- Silent self-update without device owner needs
  `UPDATE_PACKAGES_WITHOUT_USER_ACTION` in the manifest plus "Install unknown
  apps"; the relaunch after it needs "Display over other apps" (otherwise
  `BAL_BLOCK`). Where that is missing, or "Install updates automatically" is
  off, the panel asks (dialog while the display is on).
- Wake word: the frontend must be the single-precision tflite-micro variant
  (cosf/log1pf, as pymicro-features and ESPHome build it), not the older
  double one in the TensorFlow repo; LiteRT must run without XNNPACK, else
  probabilities drift from the reference by up to 0.04.
- The emulator's idle timeout may be left at a few seconds by earlier tests:
  a dialog disappears with the display. `tools/panel.sh cmd --ei idle 300`.
