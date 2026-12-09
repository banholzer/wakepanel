# Releasing WakePanel

One app, three builds (Gradle flavours), one signing key:

| Flavour | Where | Updates | Signed by |
|---|---|---|---|
| `github` | GitHub Releases, release channel of the update source | itself (update/Updater) | release key |
| `fdroid` | F-Droid, IzzyOnDroid | the store | release key (reproducible build) |
| `play` | Google Play | Play | Play App Signing (see below) |

The `github` build has the install permissions and the self-update; `fdroid` and
`play` have neither. `play` also leaves out `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`
and opens the battery optimisation list instead. All three use the package
`de.patrick_banholzer.wakepanel`; with the same signature, users can move between
GitHub, F-Droid and IzzyOnDroid without losing their settings.

Release builds come out of Gradle unsigned. `tools/release.sh` builds, signs,
checks and publishes them; the key is only needed for signing.

## Version numbers

`versionName` is `major.minor.patch`, `versionCode` is
`major * 10000 + minor * 100 + patch` (0.1.0 → 100, 1.2.3 → 10203). Both are in
`app/build.gradle.kts`, where F-Droid reads them; `tools/release.sh prepare`
writes them. Debug builds keep the commit-time codes (around 480000 in late
2026) and their own package (`...wakepanel.debug`), so they never meet a release.

## One-time setup

### The release key

Create it once, on the machine that signs releases (asks for a password):

```sh
mkdir -p ~/.config/wakepanel/keys && chmod 700 ~/.config/wakepanel/keys
keytool -genkeypair -v -storetype PKCS12 \
  -keystore ~/.config/wakepanel/keys/wakepanel-release.p12 \
  -alias wakepanel -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=WakePanel"
```

Losing the key or its password means no more updates for anyone who installed
a release. Before the first release:

- copy the `.p12` to two places (e.g. cloud storage and an offline stick); the
  file is encrypted with the password;
- keep the password in a password manager and on paper, apart from the file;
- check a copy: `keytool -list -keystore <copy>`.

Tell `tools/release.sh` where the key is, in `~/.config/wakepanel/release.env`:

```sh
WAKEPANEL_RELEASE_KEYSTORE=~/.config/wakepanel/keys/wakepanel-release.p12
WAKEPANEL_RELEASE_KEY_ALIAS=wakepanel
```

The password is not stored; `tools/release.sh sign` asks for it.

Pin the certificate, so every release is checked against it:

```sh
tools/release.sh pin
```

It asks for the password (which checks it, too), writes the certificate's
SHA-256 to `tools/release-cert.sha256` and into the F-Droid recipe
(`AllowedAPKSigningKeys`). Commit both files. PKCS12 keeps even the
certificate encrypted, so there is no way to read it without the password.

### Release update channel

With `~/.config/wakepanel/updates.env` set up for GitHub Pages (README,
"Updates without touching the tablet"), the `github` build gets
`<pages>/release/` built in, and `tools/release.sh publish` puts each release
there. Without it, the `github` build has no update URL until the user enters one.

### GitHub

The repository must be public (F-Droid builds from source; IzzyOnDroid and
users download from the releases).

## Each release

1. Write what changed, at most 500 characters, as
   `fastlane/metadata/android/en-US/changelogs/<versionCode>.txt` (and the German
   one in `de-DE/`), and commit it.
2. `tools/release.sh prepare 0.2.0`: sets the version, commits "Release 0.2.0",
   tags `v0.2.0` (locally) and builds: tests, lint and the unsigned builds into
   `dist/0.2.0/unsigned/`.
3. `tools/release.sh sign`: asks for the keystore password and signs
   `dist/0.2.0/`.
4. `tools/release.sh publish`: checks signatures, certificate, versions and
   permissions, pushes `main` and the tag, creates the GitHub release with both
   APKs and `SHA256SUMS`, and publishes the release channel.
5. Upload `dist/0.2.0/wakepanel-0.2.0-play.aab` in the Play Console (production or
   a test track) with the changelog.

F-Droid and IzzyOnDroid pick up the new tag by themselves.

The `Release` workflow builds and tests every tag again without the key
(artifact "unsigned"). For signing in CI instead, see the comment at the top of
`.github/workflows/release.yml`: an environment `release` with a required
reviewer, the key as secrets, and the variable `WAKEPANEL_CI_SIGNING=true`. Then
step 3 and 4 become: push the tag, approve the run. The release channel is then
not published (it needs the Pages repository).

## F-Droid

Requirements met: free licence, no Google Play Services, Firebase, trackers or
ads, everything builds from the repository with Gradle.

1. Check the build with fdroidserver before submitting (scanner and build from
   the tag):
   `fdroid build -v -l de.patrick_banholzer.wakepanel` in a checkout of
   fdroiddata with the recipe added. Open points it may raise:
   - LiteRT (`com.google.ai.edge.litert`, Apache-2.0) comes from Google's Maven
     repository with prebuilt native libraries. If F-Droid does not accept it,
     the `fdroid` flavour has to do without the on-device wake word.
   - `app/src/main/assets/wake/*.tflite` (Hey Jarvis, Okay Nabu, Hey Mycroft)
     are binary models (Apache-2.0, from the ESPHome micro_wake_word models);
     their source is the model collection.
   - compileSdk 37.2 must be available on the build server.
2. Open a merge request with `tools/fdroid/de.patrick_banholzer.wakepanel.yml`
   (`AllowedAPKSigningKeys` filled in by `tools/release.sh pin`) as
   `metadata/de.patrick_banholzer.wakepanel.yml` on
   <https://gitlab.com/fdroid/fdroiddata>.
3. F-Droid builds the `fdroid` flavour, compares it with
   `wakepanel-<version>-fdroid.apk` from the release (`Binaries`) and ships it with
   the release signature. If the builds differ, it ships nothing: then fix the
   difference, or drop `Binaries`/`AllowedAPKSigningKeys` and let F-Droid sign
   (that build cannot update a GitHub install, and the other way round).

Review takes weeks to months. The store texts and pictures come from
`fastlane/metadata/android/`.

## IzzyOnDroid

Faster than F-Droid: it takes the signed APK from the GitHub release. Request
inclusion at <https://gitlab.com/IzzyOnDroid/repo> (issue "Request for
inclusion") with the repository URL, and name the asset
`wakepanel-<version>-fdroid.apk` (no self-update). Same metadata folder.

## Google Play

### Account and testing

- Developer account (one-time fee, identity check). The developer name is
  public.
- New personal accounts must run a **closed test with at least 12 testers who
  stay opted in for 14 days** before they can apply for production. Testers
  join with a Google account through the test link; a phone is enough.
- Testers need something to look at: a dashboard URL. See "App access" below.

### Signing

Choose before the first upload; it cannot be undone:

- **Own app signing key (recommended here):** "Use existing app signing key",
  export the release key with Google's PEPK tool and upload it. Play builds
  then carry the same signature as GitHub and F-Droid. Create a separate upload
  key (same `keytool` command, another file and alias) and set
  `WAKEPANEL_UPLOAD_KEYSTORE`/`WAKEPANEL_UPLOAD_KEY_ALIAS` in `release.env`.
  Google then holds a copy of the release key.
- **Key generated by Google:** simpler, but Play installs and the other builds
  cannot update each other.

### Store listing

From `fastlane/metadata/android/{en-US,de-DE}/`: title, short and full
description, icon (512×512), feature graphic (1024×500), and screenshots in
`en-US/images/{phone,sevenInch,tenInch}Screenshots/` (the demo dashboard and two
settings tabs, from the emulator: `tools/demo-dashboard/` served on the build
machine, `wm size`/`wm density` for phone and 7" sizes, `tools/panel.sh shot`,
status and task bar cropped off). A shot of the Live tab is still missing: debug
builds show the simulator controls there, so it needs a release build.

### App content (Policy → App content)

- **Privacy policy:** <https://github.com/banholzer/wakepanel/blob/main/PRIVACY.md>
  (once the repository is public).
- **Ads:** no. **Target audience:** 18 and over (not designed for children).
  **Content rating:** questionnaire, category "Utility"; no user-generated
  content, no sharing of location.
- **App access:** the app needs a dashboard URL. Provide one that works without
  login: the demo dashboard (`tools/demo-dashboard/`, one static page) on GitHub
  Pages, and
  write: "Open the app, tap the bottom-right corner five times, enter the URL
  under Display → Dashboard URL. No account needed."
- **Data safety** (draft; data goes only to servers the user configures):
  - Collected (optional, user's choice, not shared, for app functionality):
    audio (voice assistant: after a tap or the wake word, to the user's Home
    Assistant), photos (camera pictures: to the user's MQTT broker or as an
    MJPEG stream on the local network), device info (battery, storage, Wi-Fi,
    IP address to the user's MQTT broker).
  - Encrypted in transit: no (MQTT can use TLS, the voice assistant's ESPHome
    API connection is encrypted with the key Home Assistant sets; the camera
    streams are plain HTTP on the local network).
  - Users can request deletion: not applicable, the developer stores nothing.
- **Foreground service types** (declaration plus a short video each):
  - *camera:* "WakePanel is a wall panel display. While the display is off,
    the front camera detects a person entering the room to wake the display.
    Frames are analysed on the device and discarded."
  - *microphone:* "Optional voice assistant, off by default. After a tap on the
    microphone button or the wake word, audio goes to the user's own Home
    Assistant server; with the wake word on, audio is analysed on the device
    while the panel runs, also with the display off."
  - *specialUse:* "Wall panel display power management: wakes the display on
    room light changes and turns it off after the idle timeout while the
    screen is off, when camera access is not granted."
- **Device admin** (`lockNow` to switch the display off): explained in the
  description and in the app before it is enabled.

### Trademarks

"Home Assistant" only as "for Home Assistant" in texts, not in the app name or
icon. The descriptions say WakePanel is not affiliated with Home Assistant or
the Open Home Foundation.

## Android developer verification

Google requires apps installed outside Play on certified devices to come from
registered developers: since 30 September 2026 in Brazil, Indonesia, Singapore
and Thailand, worldwide planned for 2027. For the GitHub, IzzyOnDroid and
F-Droid builds (reproducible, with the release signature) that means: verify
as a developer and register the package with the release certificate. Check
the current rules before 2027; details have changed several times.
