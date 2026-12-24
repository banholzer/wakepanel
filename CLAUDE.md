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
- `esphome/` pure Kotlin ESPHome native API, device side (Noise, protobuf,
  sessions) for the voice satellite; `tools/esphome-check/check.py` plays Home
  Assistant's part with the real `aioesphomeapi`.
- `app/` Android app; `src/debug/` holds the adb control receiver.
- `docs/architecture.md`, `docs/testing.md`, `docs/hardware-checklist.md`, `docs/home-assistant.md`,
  `docs/tablet-setup.md`.
- `tools/panel.sh` adb helper; `tools/updates.sh` update source;
  `tools/mock-dashboard/` test page; `tools/demo-dashboard/` page for store
  screenshots and app reviewers.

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
./gradlew :esphome:test                   # ESPHome API: Noise vector, api.proto schema, sessions
./gradlew :app:testGithubDebugUnitTest :app:lintGithubDebug :app:assembleGithubDebug
# instrumented tests: see docs/testing.md (install APKs, am instrument)
tools/release.sh pin|prepare|build|sign|verify|publish   # releases, docs/releasing.md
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
- Flavours `github` (self-update), `fdroid`, `play`; release builds are unsigned
  and `tools/release.sh sign` signs them with v2+v3 only and
  `--alignment-preserved`: anything else changes bytes before the signing block
  and breaks F-Droid's reproducible build. Release versionCode/versionName are
  literals in `app/build.gradle.kts` (F-Droid parses them); debug builds keep
  commit-time codes. Process: `docs/releasing.md`.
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
- After `wm size`/`wm density` on the emulator the WebView keeps its old
  layout until the app process restarts (`adb shell run-as <pkg> kill <pid>`
  worked; after `am force-stop` the old instance was still there). The
  WebView also caches pages from `python3 -m http.server`: a new port gives a
  fresh page.
- Settings must also work on a phone in portrait (Play reviewers and testers):
  below `NARROW` (400 dp) labels go above their controls.
- Voice is an ESPHome device (Wyoming was removed 2026-12): message ids and
  field numbers live in `esphome/.../Messages.kt` and are checked against
  `api.proto`. Home Assistant sets the key itself over the all-zero Noise key
  (provisioning); a plaintext session never gets the voice assistant. Send a
  `wake_word_id` only with wake word audio: aioesphomeapi treats an id as
  "audio before the wake word follows". Socket writes go through each
  session's queue (the button calls from the main thread).
- Camera popup: Home Assistant's own more-info dialog, opened with its
  `hass-more-info` event and closed with `close-dialog` on the dialog element.
  `hass-more-info` with `entityId: null` leaves `more-info-entity-id` in the
  URL, and the next reload opens the camera again. These are frontend
  internals: re-check them when the popup stops working after an HA update.
- `tools/panel.sh cmd` applies settings after commands: `--es method
  DEVICE_ADMIN --es display off` in one call still uses the old method.
- The emulator may exit while loading its `default_boot` snapshot: start it
  with `-no-snapshot`.
- The emulator's idle timeout may be left at a few seconds by earlier tests:
  a dialog disappears with the display. `tools/panel.sh cmd --ei idle 300`.
