# Architecture

```
                 ┌──────────────── app (Android) ────────────────────────────┐
 front camera ──►│ CameraFrameSource ─┐                                       │
 (CameraX,       │   (throttled,      │                                       │
  Y plane only)  │    exposure meta)  ├─► DetectionPipeline ─► MotionDetector │◄── :motion (pure Kotlin)
 simulated   ───►│ SyntheticFrameSource┘     (worker thread)                  │
 camera (debug)  │                                │ events                    │
 light sensor ──►│ AmbientLightMonitor ─► LuxLightDetector ──┤                │
                 │                                           ▼                │
 touch ─────────►│ KioskActivity ──────────────────────► PanelHub ◄── screen  │
                 │   web view, dim overlay,                │  │     on/off    │
                 │   corner gesture                        │  │  broadcasts   │
                 │        ▲  displayState (StateFlow)      │  ▼               │
                 │        └────────────────────────── WakeController         │
                 │                                    (state machine)         │
                 │                                         │                  │
                 │                         ScreenPower: lockNow / wake lock   │
                 │                         KioskPolicy: lock task, DO policies│
                 └────────────────────────────────────────────────────────────┘
```

## Modules

- **`:motion`** — plain Kotlin/JVM, no Android. `MotionDetector` (frames →
  MOTION / LIGHT_ON / LIGHT_OFF), `LuxLightDetector`, `FrameThrottler`,
  `BlockGrid`, and the simulation (`sim/SyntheticScene`, `Scenario`,
  `Scenarios`) used by tests and by the debug build's simulated camera.
- **`:esphome`** — plain Kotlin/JVM, no Android: the device side of the
  ESPHome native API that the voice satellite speaks. `Transport` (plaintext
  and Noise framing, the handshake and the rejections Home Assistant's client
  understands), `NoiseResponder`/`CipherState`
  (Noise_NNpsk0_25519_ChaChaPoly_SHA256 on BouncyCastle's X25519 and
  ChaCha20-Poly1305, which Android 8 lacks), `ProtoWriter`/`ProtoMessage` (a
  hand-written protobuf codec for the few messages used; `Messages.kt` holds
  their ids and field numbers, checked against `api.proto`), `ApiServer`
  (sessions, key provisioning, device info, voice messages to and from a
  `VoiceListener`).
- **`:app`** — the Android app.

## Key classes (app)

| Class | Role |
|---|---|
| `WakePanelApp` | Holds the singletons (settings, hub, kiosk policy) |
| `settings/SettingsRepository` | DataStore-backed `PanelSettings` |
| `power/WakeController` | Pure state machine AWAKE/ASLEEP: idle timer, detections, touch, external screen events |
| `power/PopupController` | Pure state machine for the camera popup: which camera, how long; the idle timer is held meanwhile |
| `power/PanelHub` | Wires inputs to the controller on the main thread; exposes `displayState` and `diagnostics`; `dump()` for dumpsys |
| `power/ScreenPower` | Real screen off (`DevicePolicyManager.lockNow`) and on (wake lock with `ACQUIRE_CAUSES_WAKEUP`) |
| `sensing/SensorService` | Foreground service (type camera) holding the detection pipeline and a partial wake lock while the screen is off |
| `sensing/CameraFrameSource` | CameraX `ImageAnalysis`, lowest AE fps range, ~320×240, exposure metadata via Camera2 interop |
| `kiosk/KioskPolicy` | Lock task, device-owner policies, home-screen alias, suspend on exit |
| `ui/KioskActivity` | Full-screen web view, dim overlay, swallows the waking touch, corner gesture, pull to refresh |
| `ui/PanelWebView` | Web view setup (storage, retry, renderer recovery, text zoom fixed at 100 %), touch bridge that tells pull to refresh whether the page takes a downward drag; opens and closes Home Assistant's camera dialog; microphone for the dashboard's origin only |
| `ui/SettingsActivity` | PIN gate, settings, live calibration view |
| `integration/HaBridge` | Home Assistant over MQTT, run by `SensorService`: discovery, states once a second when changed, commands; reconnects with backoff, last will for availability |
| `integration/mqtt/MqttSession` | Small MQTT 3.1.1 client (QoS 0, last will, TLS, keep-alive) on a socket; `MqttCodec` is the pure packet format |
| `integration/Discovery`, `Commands` | Pure: the device discovery payload, and command topic + payload → `PanelAction` |
| `sensing/CameraTap`, `Nv21` | JPEGs from the detector's camera frames, only while a viewer or snapshot wants one; YUV_420_888 → NV21, rotated upright |
| `integration/PanelHttpServer` | `/stream.mjpeg` and `/snapshot.jpg` with basic auth, run by `SensorService` when the stream is on |
| `voice/VoiceSatellite`, `PcmPlayer` | Assist satellite over the ESPHome API (`:esphome`, TCP 6053, zeroconf `_esphomelib._tcp` with ESPHome's TXT records): starts a pipeline after a tap or a wake word and streams 16 kHz mic audio (with the 1.5 s before a wake word when Home Assistant wants to check it), follows the pipeline events, plays the answer streamed as PCM and reports it finished, continues a conversation Home Assistant asked to continue. One recording loop serves both the stream and the wake words. The encryption key Home Assistant sets lives in `SecretStore` |
| `voice/MediaDecoder` | Announcements: downloads the URL and decodes it to 16-bit PCM (MediaExtractor/MediaCodec; WAV read directly) for `PcmPlayer` |
| `voice/VoiceIdentity` | The panel as an ESPHome device: a made-up, locally administered MAC (Home Assistant's id), `wakepanel-xxxxxx` as name |
| `voice/RadioVoice` | Optional "radio voice" applied by `PcmPlayer`: band-pass 150–7000 Hz, presence peak, feedback comb, a limiter near full scale (16-bit PCM, any rate) |
| `voice/wake/MicroFrontend` | TFLite Micro audio frontend ported to Kotlin (window, fixed-point KISS FFT, mel filterbank, noise reduction, PCAN, log): 40 features per 10 ms, identical to the C original |
| `voice/wake/WakeWord` | microWakeWord streaming models on LiteRT (reference kernels, no XNNPACK; Hey Jarvis, Okay Nabu, Hey Mycroft, up to two at once on the same features), sliding-window decision with a 3 s cool-down as in ESPHome |
| `integration/DeviceStats`, `SecretStore` | Battery, storage, memory, Wi-Fi, volume; the keystore-encrypted MQTT password |
| `update/Updater` | Self-update from an update source: `version.properties` + APK, SHA-256, `PackageInstaller` (silent as device owner), relaunch note for `BootReceiver` |

## Threading

- Detection runs on the frame source's worker thread; results reach the hub
  through `StateFlow` (diagnostics) and `scope.launch(Dispatchers.Main)` (events).
- All state machine calls happen on the main thread.
- Settings changes and display-change suppression are handed to the worker
  through volatile fields and applied at the next frame.

## Display change suppression

Every display transition records `lastDisplayChangeNanos`. The camera detector
ignores events for 2.5 s after it (relearning the scene meanwhile), the light
sensor detector likewise. Without this, a panel in a dark room would wake
itself: switching the screen off makes the room darker, which looks like
"light off" or motion. `ScenarioTest.displayTurningOffWithoutSuppressionWouldWakeItself`
documents that loop.
