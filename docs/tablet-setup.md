# Setting up a tablet (no factory reset)

This keeps the tablet's accounts and data. It gives everything except the hard
kiosk lock, which needs device owner and therefore a reset (see README,
"Device owner provisioning"). Menu names are from Samsung One UI; stock
Android is similar.

## Install, once

On the machine that builds and serves updates, `tools/updates.sh publish debug` (and
`install-service`, see below). Then on the tablet:

1. Open `http://<build-host>:8765/` in the browser (or the GitHub Pages URL, if
   updates are published there, see README) and tap "Install debug build".
2. Android asks to allow the browser to install unknown apps: allow it, then
   install.

A published build already knows where its updates come from, and debug builds
check every 5 minutes, also while the display is on (settings → Updates).

Alternatively with a cable: Developer options → USB debugging, then
`tools/panel.sh deploy` on the build machine (or over Wi-Fi: Developer options →
Wireless debugging → "Pair device with pairing code", `adb pair
<ip>:<pair-port> <code>`, `tools/panel.sh deploy <ip>:<port>`).

## Once, in WakePanel (settings: 5 taps in the bottom-right corner)

- Dashboard URL.
- Allow the camera when asked.
- Permissions and system:
  - "Device admin" on, for a display that is really off (optional; without
    it the display is dimmed to black).
  - "May start in the background" → allow ("Display over other apps"), so the
    panel comes back after a restart and after an update.
  - "Exempt from battery optimisation".
- Updates → "Allow installing updates" ("Install unknown apps" for
  WakePanel). From then on updates install without asking (Android 12+).
  The update source URL is filled in already.
- Kiosk: "Use as home screen" and "Start on boot" (and a PIN). Without device
  owner the kiosk lock uses screen pinning, which can be left with a gesture.

## Samsung battery management

Settings → Battery → Background usage limits: add WakePanel to "Never
sleeping apps", and make sure it is not under "Sleeping apps" or "Deep
sleeping apps".

## Google Play Protect

Play Protect scans every app that does not come from the Play Store. It may
call WakePanel potentially harmful (a debug-signed app that asks for device
admin, overlay and installing updates looks like that to it) and then stops
the update to show a warning. Updates are then no longer silent. For a test
tablet: Play Store → profile picture → Play Protect → settings (gear) → turn
off "Scan apps with Play Protect". This switches the scan off for every app on
the tablet; turn it back on when the tablet no longer gets development builds.

## On the update source (build machine)

Not needed with GitHub Pages as the update source (README, "Self-update").

The tablet must reach it: on a machine with a firewall, allow the port from
the LAN, for example `sudo ufw allow from 192.168.0.0/16 to any port 8765 proto tcp`.
Run it permanently with `tools/updates.sh install-service`.
