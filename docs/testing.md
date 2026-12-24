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
events, the hold while a popup is open), `PopupControllerTest` (duration,
touch, replacing, talking; which origin may get the microphone), `SmallLogicTest` (corner gesture, PIN, URL, settings mapping),
`WakeWordTest` (the audio frontend against the C original, value for value,
on 2.5 s of test audio; the detection rule; the audio kept before a wake
word; the made-up MAC; a model for every offered wake word), `RadioVoiceTest` (the radio voice keeps the voice band, saturates
instead of wrapping, gives the same output however the audio is chunked).

The reference data in `app/src/test/resources/wake` and
`app/src/androidTest/assets/wake` came from `pymicro-features` 2.0.2 and
`pymicro-wakeword` 2.5.0 (what Home Assistant uses); the speech clips are
synthesised with Piper (`en_US-lessac-medium`, `de_DE-thorsten-medium`).

## 3. ESPHome API on the JVM

```sh
./gradlew :esphome:test
```

`NoiseTest` (the responder against the Noise_NNpsk0_25519_ChaChaPoly_SHA256
test vector from cacophony, public domain, in `src/test/resources`; a wrong
key and a tampered message are refused), `ProtoSchemaTest` (every message id
and field number in `Messages.kt` against aioesphomeapi's `api.proto`, MIT,
copied into `src/test/resources`; the codec round trip), `ApiServerTest`
(over loopback with a test client playing Home Assistant: plaintext device
info, provisioning the key over the all-zero key, plaintext and the
provisioning key refused afterwards, the voice assistant only with the key,
wake word audio fields only when asked for, removing the key, the key
surviving a restart).

With Home Assistant's own client (`aioesphomeapi`, pinned to the version in
Home Assistant's `esphome/manifest.json`; CI runs this too):

```sh
pip install aioesphomeapi==46.30.0
./gradlew :esphome:runTestDevice -Pport=16053 &   # answers a conversation by itself
python3 tools/esphome-check/check.py 127.0.0.1 --port 16053 --forget --announce http://example.invalid/x.mp3
```

`check.py` plays Home Assistant's part step by step (plaintext device info,
provisioning, "requires encryption", encrypted device info, wake word
configuration, a conversation with wake word audio, a streamed answer, an
announcement, removing the key). Against the app: `adb forward tcp:16053
tcp:6053`, then the same command; a conversation needs the microphone button
(`tools/panel.sh cmd --es voicecmd talk`) or a wake word
(`--es voicecmd wake` simulates one). With `--key` it skips provisioning,
`--wake-words okay_nabu,hey_mycroft` sets the active ones, `--only-announce
--announce url1,url2` plays announcements only.

When updating `api.proto` from aioesphomeapi, run `ProtoSchemaTest`; bump the
pinned client version with Home Assistant's.

## 4. Emulator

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

Voice satellite (ESPHome API), checked 2026-12-09 on the emulator with
`tools/esphome-check` (aioesphomeapi 46.30.0, the version Home Assistant 2026.12
pins) playing Home Assistant's part (`adb forward tcp:16053 tcp:6053`, `pm
grant … RECORD_AUDIO`, `--ez voice true`): a new panel offers provisioning and
shows only its device info in plaintext; the key set over the all-zero key;
plaintext then refused; encrypted device info, three wake words offered, two
set active (Okay Nabu, Hey Mycroft: both models load); the microphone button →
a pipeline start without wake word and 16 kHz audio until the VAD end; a
simulated wake word → "Okay Nabu" with 48000 bytes (1.5 s) before it; a 1 s
streamed answer → "finished" 0.6 s after its last chunk; announcements MP3
(22 kHz mono), WAV (16 kHz) and FLAC (48 kHz stereo) served from the build
machine (10.0.2.2) played and finished, a missing URL reported as failed;
"forget pairing" (`--es voicecmd forget`) → provisionable again, and the
zeroconf TXT record follows (`api_encryption_supported` ↔ `api_encryption`).

Camera popup, checked 2026-12-24 with `tools/mock-dashboard/camera.html`, a
stand-in for Home Assistant's dialog (load it from `127.0.0.1`, which counts as
a secure context; its title, in `chrome://inspect` or the WebView's `/json`,
carries the state): `--es popup camera.door` wakes from dimmed and from really
off, outlasts the idle timeout and closes after `--ei popupsec`; another camera
replaces it; `none`, the dialog's close button and display off close it; an
unknown entity and a page that is not Home Assistant end after 15 s with a
reason in the event log; asked for during a page load it opens afterwards. The
microphone is refused without a popup and granted with one; with
`tools/esphome-check` connected, `dumpsys audio` shows the wake word's recorder
gone while the page has the microphone and back after the popup. Over MQTT:
both entities, and `light.kitchen` or an id with script in it ignored.
On the Galaxy Tab S6 Lite with the real Home Assistant (2026.12.3) the same
day: from a dark display its own camera dialog opened over the dashboard and
closed after 60 s, with the MQTT camera (stills) and with an MJPEG camera
(moving). Not checked: WebRTC cameras and talking.

Text size: with `adb shell settings put system font_scale 1.3` the Home
Assistant login page looks the same as at 1.0 (before the fix the text grew
and the boxes did not).

## What the emulator cannot tell us

See [hardware-checklist.md](hardware-checklist.md).
