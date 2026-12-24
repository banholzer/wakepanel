# WakePanel

A kiosk browser for Android wall tablets, built for Home Assistant dashboards.
Its main feature: **the display turns off when nobody is around and wakes up
when someone walks in or the light goes on**, using the front camera and the
ambient light sensor. No motion sensor, no cloud, no extra hardware.

> **Status: pre-alpha.** Tested on a **Samsung Galaxy Tab S6 Lite**
> (Android 13, One UI 5.1.1, without device owner, so without the hard kiosk
> lock) and in the Android emulator with a simulated camera; the detector is also tested against simulated
> camera streams. See [docs/hardware-checklist.md](docs/hardware-checklist.md)
> for what still needs checking on more hardware.

## Features

- Full-screen web view for any dashboard URL (Home Assistant, or anything else).
  Persistent login, automatic retry when the server is unreachable, recovery
  when the renderer crashes, optional trust for a self-signed certificate of
  the dashboard host only. Text keeps its size when the tablet's system font
  is enlarged (only the text would grow, not the cards around it).
- **Pull down to reload**; pull again within 10 seconds to also clear the
  cache (the login is kept). It does not start inside a scrolled list or on a
  slider.
- **Presence wake-up from the front camera**: a few low-resolution frames per
  second (default 3), analysed on the device. Noise, flicker, auto exposure,
  slow daylight changes and single-frame glitches do not count; a real change
  in at least 2 frames within 1 second does (both configurable).
- **Light switch detection** from the camera (exposure-corrected scene
  brightness) and the ambient light sensor. "Light on" wakes the panel; for
  "light off" you choose: ignore, wake, or turn the display off.
- **Idle timeout** of your choice; the panel keeps the screen on while awake
  (no system dimming) and switches off on its own schedule. Optional fixed
  brightness instead of adaptive brightness.
- **Two ways to turn the display off**: a black overlay at minimum backlight
  (needs no rights) or really off through device admin. A touch on the dark
  panel only wakes it; it does not press a button on the dashboard.
- **Kiosk lock** (optional, behind a PIN): with device owner rights the panel
  cannot be left (no home, recents or status bar); without them, Android screen
  pinning and the home-screen option. A hidden gesture (5 taps in the
  bottom-right corner) opens the settings.
- **Home Assistant over MQTT** (optional): the panel appears as a device with
  presence, room light, illuminance, battery, display (on/off, brightness) and
  diagnostics, and can be controlled from automations (display, reload,
  dashboard URL, timeout, volume). A doorbell or motion can **show a camera over
  the dashboard**, with two-way audio where Home Assistant offers it. Optional camera pictures: a password-protected
  MJPEG stream and snapshot, and a picture on motion. Optional voice
  assistant: the panel as an Assist satellite, added to Home Assistant like an
  ESPHome voice device and encrypted (tap to talk or say a wake word: Hey
  Jarvis, Okay Nabu or Hey Mycroft, detected on the panel and checked again by
  Home Assistant's next-generation voice; announcements and questions). See
  [docs/home-assistant.md](docs/home-assistant.md).
- Live calibration view: what the camera sees (as blocks), what changed, and
  every number the detector uses, plus an event log.
- English and German.

## Installation

- **GitHub Releases:** `wakepanel-<version>.apk` from the
  [releases](https://github.com/banholzer/wakepanel/releases). This build
  updates itself from the release channel (Settings → Updates).
- **F-Droid** and **Google Play:** in preparation.

Every release APK is signed with the same key. Its certificate's SHA-256
fingerprint is in [tools/release-cert.sha256](tools/release-cert.sha256); check
a download with `apksigner verify --print-certs wakepanel-<version>.apk`.
Setting up the tablet: [docs/tablet-setup.md](docs/tablet-setup.md).

## How the wake-up detection works

The camera runs an analysis-only stream (no preview) at about 320×240 with the
lowest frame-rate range it supports; frames beyond the analysis rate are
dropped before they are copied. Only the luma (brightness) plane is used.

1. The frame is averaged into a 32×24 block grid, which suppresses pixel noise.
2. One global gain between the frame and the learned background is estimated
   (median of block ratios). This absorbs auto exposure and light changes.
3. Each block's residual is compared with a noise-adaptive threshold; isolated
   changed blocks are ignored.
4. A frame counts as changed when enough blocks changed (the sensitivity
   setting). **Motion** needs N changed frames within a time window.
5. Scene brightness is the linearised luma divided by exposure time × ISO
   (when the camera reports them). A jump of one EV against a slow reference is
   a **light switch**. Afterwards the detector relearns while auto exposure
   settles.
6. After each display on/off, detection pauses for 2.5 s: the screen's own
   light changes what the camera sees, and would otherwise wake it again.

The code is in [`motion/`](motion/), a plain Kotlin module with no Android
dependency, tested against a simulated camera (see [Testing](#testing)).

## Display off: methods and rights

| Method | Display | Needs | Notes |
|---|---|---|---|
| Dim | Black overlay, backlight at minimum | nothing | Works everywhere; LCD backlight is dimmed, not off |
| Device admin | Really off (`lockNow`) | Device admin, enabled in the settings | Woken by a wake lock; camera keeps running in a foreground service |
| Device owner | Really off, plus full kiosk lock | `adb` provisioning once | Recommended for wall panels |

"Automatic" uses device admin when it is enabled, else dimming.

### Device owner provisioning

Device owner can only be set on a device without accounts (factory reset, then
skip the Google sign-in), once, over adb:

```sh
adb install wakepanel.apk
adb shell dpm set-device-owner de.patrick_banholzer.wakepanel/.kiosk.AdminReceiver
```

The settings have a "Give up device owner" button to undo this without a reset.
Turn the kiosk lock on in the settings; "Exit WakePanel" pauses it until the
next restart.

## Updates without touching the tablet

Two ways, both set up once per tablet:

- **During development, over Wi-Fi:** on the tablet, *Developer options →
  Wireless debugging → Pair device with pairing code*, then once
  `adb pair <ip>:<pair-port> <code>` on the build machine. After that
  `tools/panel.sh deploy <ip>:<port>` builds, installs and starts the debug
  build. The port changes after a reboot.
- **On the wall, self-update:** the panel checks an update source (every
  6 hours by default, while its display is off), downloads a newer APK, checks
  its SHA-256 and installs it silently; afterwards the panel comes back on its
  own, dark if it was dark. Silent means: as device owner, or on Android 12+
  with "Install unknown apps" allowed for WakePanel (it updates itself with
  `UPDATE_PACKAGES_WITHOUT_USER_ACTION`). Without device owner, coming back
  after the update also needs "Display over other apps" (Android blocks
  activity starts from the background otherwise). Where Android would still
  ask, or "Install updates automatically" is off, the panel asks the next
  time its display is on: *Install* or *Later* (asked again for the next
  version), and where permissions are missing it says which ones to allow.
  "Check and install now" in the settings installs right away. For development, the settings offer a 5-minute interval and
  "also while the display is on".

  A tablet does not need a factory reset or a cable for this: install the APK
  once from the update source's page in the tablet's browser, see
  [docs/tablet-setup.md](docs/tablet-setup.md). Builds published by
  `tools/updates.sh` have their update URL built in.

An update source is any HTTP directory with the APK and a `version.properties`.
`tools/updates.sh` serves one from the machine that builds the APKs:

```sh
tools/updates.sh publish debug        # build and publish a debug APK
tools/updates.sh serve                # http://<this-host>:8765/, keep it running
tools/updates.sh install-service      # or: serve permanently as a systemd user service
tools/updates.sh status               # what is published, and the URL for the panel
```

Enter `http://<this-host>:8765/debug/` (or `/release/`) under *Settings →
Updates*.

The update source can also be a GitHub Pages site, so panels get updates while
the build machine is off, and over HTTPS. Create a public repository for it (Pages
on a private one needs a paid plan), enable Pages for its `main` branch, and
put both URLs into `~/.config/wakepanel/updates.env`:

```sh
WAKEPANEL_PAGES_URL=https://<user>.github.io/<repo>/
WAKEPANEL_PAGES_REPO=https://github.com/<user>/<repo>.git
```

`tools/updates.sh publish` then builds the Pages URL in and pushes the latest
APK of each variant there, replacing the repository's history each time. The
build is still signed where it is built, so the key never leaves that machine. Every
`version.properties` names its source as `updateUrl`; a panel that finds a
different URL there switches to it, so panels move to a new source on their
own. Only an APK signed with the same key as the installed app installs:
debug builds from one machine update each other, release builds need the
same release key. `tools/release.sh publish` puts each release into the
`release/` channel. Only the `github` build updates itself: the F-Droid and
Play builds have neither the code path nor the install permissions (Google Play
does not allow apps that update themselves; F-Droid updates its builds itself).

Debug builds take as `versionCode` the number of minutes from 2026-01-01 to
the last commit (`tools/updates.sh` uses the current time instead), so every
publish is newer than the last. Releases have their own numbers (see
[docs/releasing.md](docs/releasing.md)).

## Building

Requirements: JDK 17+ (21 recommended), Android SDK with platform 37.2.

```sh
./gradlew :motion:test                      # detector tests + simulation report
./gradlew :app:testGithubDebugUnitTest      # app logic tests (JVM)
./gradlew :app:assembleGithubDebug          # debug APK (application id ...wakepanel.debug)
./gradlew :app:assembleFdroidRelease        # unsigned release APK, F-Droid flavour
```

Three flavours, one per way of distribution: `github` (direct download,
updates itself), `fdroid` and `play` (no self-update; the Play build also
leaves out the battery optimisation prompt). Release builds come out
unsigned; `tools/release.sh` signs them (see
[docs/releasing.md](docs/releasing.md)).

## Testing

- **Detector** (`./gradlew :motion:test`): 18 simulated situations (empty room
  for 10 minutes in daylight and darkness, a person walking in, standing still,
  close occlusion, light on/off with and without exposure metadata, dimmer,
  daylight ramp, glitches, flicker bands, a small moving object, the screen's
  own light) with expected outcomes. `motion/build/sim/` gets a PNG per
  scenario (frames with changed blocks, timeline of the detector) and a
  `summary.md`.
- **App logic** (`./gradlew :app:testGithubDebugUnitTest`): idle/wake state machine,
  settings gesture, PIN, settings mapping, the wake word frontend.
- **ESPHome API** (`./gradlew :esphome:test`, `tools/esphome-check`): the Noise
  handshake against the test vector, the message schema against `api.proto`,
  provisioning and the voice assistant over loopback, and the whole exchange
  with Home Assistant's own client library.
- **Emulator** (`app/src/androidTest`): the whole loop on an emulator with the
  simulated camera: idle → off, walk-in → on, light rules, no self-wake in a
  dark room, real screen-off via device admin and wake via motion, kiosk lock
  and the PIN exit. See [docs/testing.md](docs/testing.md).

Debug builds have a simulated camera (settings → frame source) and an adb
control channel (`tools/panel.sh`).

## Privacy

Camera frames are analysed in memory on the device and never stored; they
leave the panel only if you switch on camera pictures (off by default). The app talks only to the dashboard URL, the update source and,
if you switch it on, the MQTT broker you configure. Details in
[PRIVACY.md](PRIVACY.md).

## License

WakePanel is free software under the **GNU Affero General Public License v3.0**
([LICENSE](LICENSE)). You may use, modify and distribute it, including
commercially, under the AGPL's terms: whoever distributes it, or offers a
modified version over a network, must provide the corresponding source code
under the AGPL.

For use where the AGPL's terms do not fit (for example a closed-source or
rebranded product, or bundling with proprietary software), a **commercial
license** is available. See [COMMERCIAL.md](COMMERCIAL.md).

The name and logo are not covered by the code license; see
[TRADEMARK.md](TRADEMARK.md).

## Contributing

Contributions are welcome. Because WakePanel is also offered under a commercial
license, contributions need a signed Contributor License Agreement. See
[CONTRIBUTING.md](CONTRIBUTING.md).
