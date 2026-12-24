# Hardware checklist

Everything here passed in the Android 14 emulator with simulated and emulated
cameras. These points depend on real hardware and are the next steps
(first device: Samsung Galaxy Tab S6 Lite, Android 13, One UI 5.1.1, kernel 4.14.113).

## Must verify

1. **Camera with the screen really off.** Device admin mode, `lockNow()`:
   does the front camera keep delivering frames? (`tools/panel.sh dump`,
   `frames=` keeps rising.) Some vendor HALs stop the camera when the screen
   is off. If so, the "Dim" method is the fallback.
2. **Waking from off.** Motion → wake lock → screen on, panel in front, over
   the lock screen. Android 14 logs "Allowing device wake-up without
   TURN_SCREEN_ON"; check what One UI does and whether a secure lock screen
   gets in the way (use "None" or device owner).
3. **Samsung battery management.** "Sleeping apps"/"Deep sleeping apps": does
   the foreground service survive a night? Exempt from battery optimisation in
   the settings; check `Settings → Battery → Background usage limits`.
4. **Real noise and thresholds.** Empty room for an evening and a night
   (default sensitivity 50 %, 2 of 3 frames in 1 s): count false wakes in the
   event log. Walk-in latency. Dark-room behaviour.
5. **Exposure metadata.** `dump` shows `meta=N/M` and `exposure=…`. Check
   that ISO and exposure time are reported; light-switch detection is more
   reliable with them.
6. **Light switch classification.** Room light on/off with the screen off:
   LIGHT_ON / LIGHT_OFF, not MOTION. Lamp types matter (LED dimmers ramp).
7. **Ambient light sensor.** Where it sits, how fast it reports, whether the
   screen's own light reaches it (suppression window 2.5 s enough?).
8. **Power.** Overnight battery level / `dumpsys batterystats` with detection
   on vs. off. Camera sensor at its minimum AE frame rate (emulator: 15 fps).
9. **WebView version** on the device and Home Assistant login, long-running
   stability over days (renderer restarts are handled; check memory).
10. **Kiosk** with device owner on One UI: lock task, status bar, keyguard,
    reboot autostart.
11. **Self-update** on One UI without device owner: silent install
    (`UPDATE_PACKAGES_WITHOUT_USER_ACTION`), panel back in front afterwards
    ("Display over other apps"), also with the display really off via device
    admin `lockNow`. Wireless debugging deploy from the build machine.
12. **Camera popup with a real camera** (docs/home-assistant.md): live picture
    over WebRTC after waking from a long dark phase, the talk button over HTTPS,
    echo and volume while talking, and the wake word working again afterwards.
    Only checked with a mock page so far.

## Device report template

Model, Android/One UI version, WebView version, screen-off method that works,
camera with screen off (yes/no), false wakes per night, walk-in latency,
exposure metadata (yes/no), notes.
