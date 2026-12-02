# Testing

## 1. Detector on the JVM

```sh
./gradlew :motion:test
```

`ScenarioTest` runs 18 simulated situations through the detector at 3 fps and
checks the outcome. `SimulationReport` renders `motion/build/sim/<scenario>.png`
(thumbnails with changed blocks in red, timeline of changed fraction and
brightness change, event markers) and `summary.md`. Look at these when
changing the detector.

The simulated camera (`SyntheticScene`) models: a textured room, illumination,
auto exposure with gain limits, gamma-encoded luma with clipping, spatially
correlated noise that grows with gain, rolling flicker bands, torn frames,
moving objects, and the tablet's own screen light.

## 2. App logic on the JVM

```sh
./gradlew :app:testGithubDebugUnitTest
```

`WakeControllerTest` (idle, touch, motion, light rules, external screen
events), `SmallLogicTest` (corner gesture, PIN, URL, settings mapping),
`WakeWordTest` (the audio frontend against the C original, value for value,
on 2.5 s of test audio; the detection rule; the wake word in the Wyoming
info), `RadioVoiceTest` (the radio voice keeps the voice band, saturates
instead of wrapping, gives the same output however the audio is chunked).

The reference data in `app/src/test/resources/wake` and
`app/src/androidTest/assets/wake` came from `pymicro-features` 2.0.2 and
`pymicro-wakeword` 2.5.0 (what Home Assistant uses); the speech clips are
synthesised with Piper (`en_US-lessac-medium`, `de_DE-thorsten-medium`).

## 3. Emulator

One-time setup (what this repository was developed with):

```sh
sdkmanager "platform-tools" "emulator" "platforms;android-37.2" \
           "system-images;android-34;google_apis;x86_64"
avdmanager create avd -n wp34 -k "system-images;android-34;google_apis;x86_64" -d pixel_tablet
# in ~/.android/avd/wp34.avd/config.ini:
#   hw.camera.front=emulated  hw.ramSize=2048  hw.lcd.width=1920  hw.lcd.height=1200  hw.lcd.density=240
emulator -avd wp34 -no-window -no-audio -gpu swiftshader_indirect -camera-front emulated
```

On a 16 GB machine keep the AVD at 2 GB RAM and stop Gradle daemons while the
emulator runs; at 3 GB and 2560×1600 the emulator was killed by the OOM killer.

Instrumented tests (simulated camera; device owner for `KioskTest`):

```sh
./gradlew :app:assembleGithubDebug :app:assembleGithubDebugAndroidTest
adb install -r -t -g app/build/outputs/apk/github/debug/app-github-debug.apk
adb install -r -t -g app/build/outputs/apk/androidTest/github/debug/app-github-debug-androidTest.apk
adb shell dpm set-device-owner de.patrick_banholzer.wakepanel.debug/de.patrick_banholzer.wakepanel.kiosk.AdminReceiver
adb shell am instrument -w -r de.patrick_banholzer.wakepanel.debug.test/androidx.test.runner.AndroidJUnitRunner
```

`connectedGithubDebugAndroidTest` also works, but tries to uninstall the app
afterwards, which fails for a device owner.

| Test | Checks |
|---|---|
| `DisplayPowerTest.idleDimsAndMotionWakes` | idle → overlay + brightness 0; walk-in → awake |
| `…emptyRoomStaysDark` | no false wake for 10 s |
| `…lightOffIsIgnoredAndLightOnWakes` / `…lightOffWakesWhenConfigured` | light rules |
| `…displayOffDoesNotWakeItselfInDarkRoom` | feedback suppression |
| `…realScreenOffWithDeviceAdminAndMotionWake` | `lockNow` really turns the screen off, detection keeps running, motion turns it on and the panel is in front |
| `WakeWordDeviceTest` | the wake word model on LiteRT gives the reference's probabilities (within 1/256) for "Hey Jarvis" in an American voice (detected), in a German voice (0.93, not detected) and German sentences (0.00) |
| `KioskTest.homeAndRecentsDoNotLeaveThePanel` | lock task holds |
| `KioskTest.cornerGestureWithPinLeavesKiosk` | wrong PIN rejected, right PIN opens settings, exit ends lock task |

Manual checks with `tools/panel.sh` (debug builds):

```sh
adb reverse tcp:8123 tcp:8123                 # serve tools/mock-dashboard on the host:
(cd tools/mock-dashboard && python3 -m http.server 8123 --bind 127.0.0.1)
tools/panel.sh cmd --es url http://127.0.0.1:8123/ --ei idle 15 --es source SYNTHETIC
tools/panel.sh cmd --es sim walk               # person walks in
tools/panel.sh lux 300                         # light sensor
tools/panel.sh dump                            # state, detector numbers, event log
tools/panel.sh power                           # wakefulness, brightness override
```

Self-update (debug builds; the emulator AVD is device owner):

```sh
tools/panel.sh deploy                          # install the current build (commit-time versionCode)
tools/updates.sh publish debug                 # a newer build into ~/wakepanel-updates/debug
tools/updates.sh serve &                       # in another terminal or as a background task
adb reverse tcp:8765 tcp:8765
tools/panel.sh cmd --es updateurl http://127.0.0.1:8765/debug/ --es update check
adb shell dumpsys package de.patrick_banholzer.wakepanel.debug | grep versionCode
```

Checked on 2026-11-28: silent install as device owner while dark and while
awake; the panel comes back in front (also with kiosk lock on, LOCKED again)
and dark if it was dark; the automatic check runs while the display is off; a
wrong SHA-256 and an APK signed with another key are both rejected
(`INSTALL_FAILED_UPDATE_INCOMPATIBLE`), the installed version stays.

Without device owner (as on a tablet that was not reset), checked the same
day: `--ez releaseowner true`, then `adb install` (installer of record: none),
`appops set <pkg> REQUEST_INSTALL_PACKAGES allow` and `SYSTEM_ALERT_WINDOW
allow`, `--ez updateawake true --ei updateinterval 5`: the next publish
installed silently and the panel came back in front. Without
`UPDATE_PACKAGES_WITHOUT_USER_ACTION` in the manifest Android asks every time;
without `SYSTEM_ALERT_WINDOW` the relaunch is blocked (`BAL_BLOCK` in logcat).
Restore device owner afterwards for `KioskTest`:
`adb shell dpm set-device-owner <pkg>/de.patrick_banholzer.wakepanel.kiosk.AdminReceiver`.

The mock dashboard counts button taps, which shows whether the touch that wakes
the panel leaks through to the page (it must not).

Pull to refresh, checked 2026-11-28 on the mock dashboard (each reload logs
`WakePanel/Web: reload (clear cache: …)`): a pull on the card reloads, a
second one within 10 s clears the cache; a downward drag on the scrolled list
or on the slider (`touch-action: none`) does not; on the list at its top it
does. `adb shell input swipe 500 300 500 900 600` is a pull on the card.

Home Assistant over MQTT, with a throwaway broker on the build machine (the
emulator reaches the host's loopback as 10.0.2.2):

```sh
mkdir -p /tmp/mq && printf 'listener 1883 0.0.0.0\nallow_anonymous true\n' > /tmp/mq/mosquitto.conf
docker run -d --name wp-mosquitto -p 127.0.0.1:1883:1883 -v /tmp/mq:/mosquitto/config eclipse-mosquitto:2
docker exec wp-mosquitto mosquitto_sub -t 'homeassistant/#' -t 'wakepanel/#' -v   # in another terminal
tools/panel.sh cmd --ez mqtt true --es mqtthost 10.0.2.2 --ei mqttport 1883
docker exec wp-mosquitto mosquitto_pub -t wakepanel/<id>/display/set -m OFF
docker exec wp-mosquitto mosquitto_pub -t homeassistant/status -m online   # resends everything
```

Checked on 2026-11-29 (broker with a password): discovery and all states after
connecting; illuminance and `light_on`/`light_off` events with `adb emu sensor
set light`; presence on with `--es sim walk`, off 60 s later; display, brightness,
volume, timeout and reload commands; everything again after `homeassistant/status
online`; `offline` from the last will within seconds of `kill -9` on the app,
`online` again when the service restarted; `offline` when MQTT is switched off.

Camera pictures, checked 2026-11-29 with `-camera-front emulated`
(`--es source CAMERA --ez stream true --ez snapshot true --es streampass <pw>`,
`adb forward tcp:8081 tcp:8081`): 401 without or with a wrong password (after
0.5 s), snapshot 960×1280 upright with the same colours as the system camera
app, about 4 pictures a second on the stream, viewer and "left" in the event
log, a 28 kB JPEG on `wakepanel/<id>/camera`.

On the Galaxy Tab S6 Lite with the real Home Assistant (Mosquitto add-on, a
Home Assistant user as broker login), 2026-11-29: the device came up with all
entities and plausible values; the motion picture was upright with natural
colours; `light.turn_on` / `turn_off` on the display entity woke and darkened
the panel, confirmed by its own state.

Voice satellite, checked 2026-11-30 against the `wyoming` Python package
(1.11.0, the version Home Assistant uses) playing Home Assistant's part
(`adb forward tcp:10700 tcp:10700`, `pm grant … RECORD_AUDIO`, `--ez voice
true`, then `--es voicecmd talk` for the button): describe → info with an
installed satellite, ping → pong, a 1 s announcement → `played` after 1.0 s,
tap → `run-pipeline` asr→tts and 64 ms chunks of 16 kHz mono, `voice-stopped`
→ `audio-stop`, a 2 s answer → `played` after 2.1 s. The bubble shows the
transcript.

On the tablet with the real Home Assistant, 2026-12-01: added as Wyoming
integration (host and port), `assist_satellite.<name>` with the preferred
pipeline; `assist_satellite.announce` played on the panel. A second connection
that only sends `describe` (Home Assistant does this now and then, and
`wyoming.client` from the build machine) leaves the satellite connection up.

Text size: with `adb shell settings put system font_scale 1.3` the Home
Assistant login page looks the same as at 1.0 (before the fix the text grew
and the boxes did not).

## What the emulator cannot tell us

See [hardware-checklist.md](hardware-checklist.md).
