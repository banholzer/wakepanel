# Setting up a tablet (no factory reset)

This keeps the tablet's accounts and data. It gives everything except the hard
kiosk lock, which needs device owner and therefore a reset (see README,
"Device owner provisioning"). Menu names are from Samsung One UI; stock
Android is similar.

## Once, on the tablet

1. **Developer options:** Settings → About tablet → Software information →
   tap "Build number" 7 times.
2. **USB debugging:** Settings → Developer options → USB debugging on. Connect
   the tablet to the computer and allow the computer when asked.
   For later deploys without a cable, also turn on "Wireless debugging" there.

## Once, from the computer

```sh
tools/panel.sh deploy            # builds, installs and starts the debug build over USB
```

Or over Wi-Fi: Developer options → Wireless debugging → "Pair device with
pairing code", then `adb pair <ip>:<pair-port> <code>` and
`tools/panel.sh deploy <ip>:<port>`.

## Once, in WakePanel (settings: 5 taps in the bottom-right corner)

- Dashboard URL.
- Allow the camera when asked.
- Permissions and system:
  - "Device admin" on, for a display that is really off (optional; without
    it the display is dimmed to black).
  - "May start in the background" → allow ("Display over other apps"), so the
    panel comes back after a restart and after an update.
  - "Exempt from battery optimisation".
- Updates: the update source URL (for example
  `http://<computer>:8765/debug/`), automatic updates on. While developing:
  interval 5 min and "also while the display is on".
- "Check and install now" once: Android asks to allow "Install unknown apps"
  for WakePanel; allow it. From then on updates install without asking.
- Kiosk: "Use as home screen" and "Start on boot" (and a PIN). Without device
  owner the kiosk lock uses screen pinning, which can be left with a gesture.

## Samsung battery management

Settings → Battery → Background usage limits: add WakePanel to "Never
sleeping apps", and make sure it is not under "Sleeping apps" or "Deep
sleeping apps".

## On the update source (computer)

The tablet must reach it: on a machine with a firewall, allow the port from
the LAN, for example `sudo ufw allow from 192.168.0.0/16 to any port 8765 proto tcp`.
Run it permanently with `tools/updates.sh install-service`.
