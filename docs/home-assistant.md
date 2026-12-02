# Home Assistant

WakePanel can show up in Home Assistant as a device, through an MQTT broker
and MQTT discovery. Home Assistant then sees presence, the room light, the
battery and the display, and can switch the display, reload the dashboard and
change a few settings. Nothing needs to be installed in Home Assistant besides
the MQTT integration (with the Mosquitto broker add-on, for example).

Camera pictures (off by default): an MJPEG stream and snapshots from the
panel for Home Assistant's MJPEG camera, and a picture over MQTT on motion.
A voice satellite for Assist (Wyoming): tap to talk, answers and
announcements on the panel's speaker; an on-device wake word comes next.

## Setup

1. In Home Assistant, set up a broker and the MQTT integration. With the
   Mosquitto add-on, create a Home Assistant user for the panel (Settings →
   People → Users); the add-on accepts Home Assistant users.
2. On the panel, open the settings (5 taps in the bottom-right corner) →
   **Home Assistant**: switch on **Connect to Home Assistant (MQTT)**, enter the
   broker's host name or IP address, port (1883, or 8883 with TLS), user name
   and password. The status line below shows "Connected to …".
3. The device appears in Home Assistant under Settings → Devices & services →
   MQTT, named "WakePanel" and the tablet's model (change it in the panel's
   settings).

The password is stored encrypted with a key in the Android keystore and never
shown again. Anyone who may publish on the broker can control the panel, so
keep the broker's access control on.

## Entities

| Entity | Type | Notes |
|---|---|---|
| Presence | binary sensor (occupancy) | On with camera motion or a touch; off after a set time without either (default 60 s, settings → "Presence goes off after") |
| Room light | event (`light_on`, `light_off`) | Light switched on or off, from the camera and the ambient light sensor |
| Illuminance | sensor (lx) | Ambient light sensor, two significant digits; only on tablets that have one |
| Display | light (on/off, brightness) | On/off wakes or sleeps the panel like the idle timer does. Brightness sets the panel's fixed brightness (and wakes it); without a fixed brightness it shows the system's |
| Battery | sensor (%) | |
| Charging | binary sensor | |
| Reload dashboard | button | Reloads the web view |
| Volume | number (%) | Media volume |
| Dashboard URL | text (config) | http(s) URLs only, up to 255 characters |
| Display timeout | number (s, config) | 0 = never |
| Wake on motion | switch (config) | Camera wake on or off |
| Screen off method | diagnostic sensor (`display_off` / `dimmed`) | `dimmed` means the panel only covers the display with black (no device admin); an automation can warn about it |
| Power source, Battery health, Battery voltage, Power saving, Free storage, Free memory, Wi-Fi signal, IP address, Started, WebView | diagnostic sensors | System values refresh every minute, battery values every 10 s |

The panel's availability follows its connection: when the app stops, or the
tablet loses the network, the broker marks it offline (last will).

Not offered on purpose: temperature (the tablets have no room temperature
sensor; the battery's temperature says little about the room) and CPU load
(Android has not let apps read it since Android 8).

## Camera pictures

Both are off until switched on in the panel's settings (Home Assistant →
Camera pictures). While the camera delivers pictures, it runs at 1280×720
instead of 320×240; detection runs on the same frames. Android's camera
indicator shows that the camera is in use (it always does while the panel
watches for presence), and the panel's event log notes each stream viewer.

**Stream:** `http://<tablet>:8081/stream.mjpeg` (about 5 pictures a second
while someone watches) and `http://<tablet>:8081/snapshot.jpg`, with basic
auth: user `wakepanel` and the password shown in the settings (made up by the
panel; "New password" replaces it). In Home Assistant: Settings → Devices &
services → Add integration → **MJPEG IP Camera**, with both URLs, the user
and the password. The stream is plain HTTP for the local network; do not
forward the port to the internet.

**Picture on motion:** with MQTT on, a camera entity "Camera" gets a picture
when the panel connects and then on motion, at most every 10 seconds. Handy
for notifications ("someone is in the hallway", with the picture).

## Voice assistant (Assist satellite)

Off by default. Settings → Voice → **Voice assistant**: switch it on
and allow the microphone. The panel then offers itself on the network as an
Assist satellite over the Wyoming protocol (port 10700, zeroconf
`_wyoming._tcp`). In Home Assistant it appears under Settings → Devices &
services as a discovered **Wyoming Protocol** device; add it (or add the
integration by hand with the panel's IP address and port 10700). Then choose
the Assist pipeline on the new device page.

- **Talk:** say **"Hey Jarvis"** (with the wake word on, see below) or tap
  the microphone button (bottom left). The panel listens until
  Home Assistant detects the end of the sentence (at most 15 seconds), shows
  what it understood and the answer, and plays the answer at the media volume
  (the Volume entity).
- **Announcements:** `assist_satellite.announce` with the panel's satellite
  entity plays a message or media on the panel.
- Without the wake word the microphone records only after a tap; nothing is
  streamed otherwise. Android's microphone indicator shows while it records.
- **Only your Home Assistant may connect.** Wyoming itself has no login, and
  whoever runs the satellite receives what the microphone hears after the wake
  word. So the panel pairs with the first Home Assistant that connects and
  writes its address to Settings → Voice → **Home Assistant (host or IP)**;
  connections from other addresses are closed (the event log names them). Enter
  the address there yourself to fix it in advance, and clear the field when
  Home Assistant moves to another address, so the panel pairs anew.
- Not yet: "ask and wait for an answer"
  (`assist_satellite.start_conversation`), which Home Assistant does not offer
  for Wyoming satellites yet.

### Wake word "Hey Jarvis"

Settings → Voice → **Wake word "Hey Jarvis"** (off by default). The
microphone then stays open and the panel itself listens for the wake word with
a [microWakeWord](https://github.com/kahrendt/microWakeWord) model (the
"Hey Jarvis" model of ESPHome's voice devices, run with LiteRT). Audio leaves
the panel only after the wake word, as after a tap; the panel tells Home
Assistant which wake word it heard. Android's microphone indicator stays on
while the wake word listens.

- It does not listen while the panel itself speaks (answers, announcements).
- After a detection it waits about 3 seconds before it can trigger again.
- The model was trained on English pronunciation: say "Hey Jarvis" the
  English way. A synthetic German voice scored 0.93 against a threshold of
  0.97 in the tests (see [testing](testing.md)), so a strong accent may need
  a second try.
- It also works while the display is off; the conversation wakes the panel.

### The panel's voice

Home Assistant picks the voice: it is the text-to-speech voice of the
pipeline chosen on the device page. To give only the panel another voice
(say a male one), copy the pipeline under Settings → Voice assistants, set the
voice there, and choose the copy on the panel's device page; everything else
keeps the preferred pipeline.

Settings → Voice → **Radio voice** (off by default) makes answers and
announcements sound a little tinny, as over a radio: the panel narrows the band
(150–7000 Hz), adds a presence peak, and a light metallic
resonance before it plays them. It takes effect with the
next answer.

Sentences that work out of the box include lights ("Schalte Wohnzimmer
aus"), weather ("Wie ist das Wetter?") for exposed entities, and anything
with a sentence trigger in an automation.

## Topics

All below `wakepanel/<device id>/` (the id is shown in the panel's settings):

- `availability`: `online` / `offline` (retained)
- `<entity>`: state, e.g. `battery` → `87`, `display` → `ON`
- `camera`: JPEG bytes (only with "Picture to Home Assistant on motion")
- `<entity>/set`: commands, e.g. `display/set` ← `OFF`, `brightness/set` ← `60`,
  `reload/set` ← `PRESS`, `url/set` ← `http://homeassistant.local:8123/lovelace/1`
- Discovery: `homeassistant/device/<device id>/config` (retained). When Home
  Assistant announces itself on `homeassistant/status`, the panel sends the
  configuration and every state again.

## Examples

Keep the battery between 20 and 80 % with a smart plug (tablets that are
charged all the time for years can swell):

```yaml
automation:
  - alias: Panel charger
    triggers:
      - trigger: numeric_state
        entity_id: sensor.wakepanel_flur_battery
        below: 20
        id: "on"
      - trigger: numeric_state
        entity_id: sensor.wakepanel_flur_battery
        above: 80
        id: "off"
    actions:
      - action: "switch.turn_{{ trigger.id }}"
        target:
          entity_id: switch.panel_charger
```

On Samsung tablets, One UI's own "Protect battery" (stops at 85 %) is an
alternative without a smart plug.

Wake the panel and show the front door when the doorbell rings:

```yaml
automation:
  - alias: Doorbell on the panel
    triggers:
      - trigger: state
        entity_id: binary_sensor.doorbell
        to: "on"
    actions:
      - action: text.set_value
        target:
          entity_id: text.wakepanel_flur_dashboard_url
        data:
          value: http://homeassistant.local:8123/lovelace/door
      - action: light.turn_on
        target:
          entity_id: light.wakepanel_flur_display
```

Entity ids depend on the device name; look them up on the device page.

## Coming next

- More wake words ("Okay Nabu", "Hey Mycroft", "Alexa") and a sensitivity
  setting.
