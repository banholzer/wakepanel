# Home Assistant

WakePanel can show up in Home Assistant as a device, through an MQTT broker
and MQTT discovery. Home Assistant then sees presence, the room light, the
battery and the display, and can switch the display, reload the dashboard and
change a few settings. Nothing needs to be installed in Home Assistant besides
the MQTT integration (with the Mosquitto broker add-on, for example).

Camera pictures (off by default): an MJPEG stream and snapshots from the
panel for Home Assistant's MJPEG camera, and a picture over MQTT on motion.
A voice satellite for Assist (as an ESPHome device): wake words detected on
the panel or a tap to talk, answers and announcements on the panel's speaker.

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
Assist satellite that speaks the ESPHome native API (port 6053, zeroconf
`_esphomelib._tcp`), as Home Assistant's own voice devices do. In Home
Assistant it appears under Settings → Devices & services as a discovered
**ESPHome** device named after the panel; add it (or add the ESPHome
integration by hand with the panel's IP address and port 6053). On the new
device page, choose the wake words and the voice assistant (pipeline) for each.

- **Talk:** say a wake word (with wake words on, see below) or tap
  the microphone button (bottom left). The panel listens until
  Home Assistant detects the end of the sentence (at most 15 seconds), shows
  what it understood and the answer, and plays the answer at the media volume
  (the Volume entity).
- **Announcements:** `assist_satellite.announce` with the panel's satellite
  entity plays a message or media on the panel (the panel downloads and
  decodes it: MP3, FLAC, WAV, Ogg and what else Android decodes).
- **Questions:** `assist_satellite.start_conversation` and
  `assist_satellite.ask_question` speak and then listen without a wake word.
  When an answer asks something back, the panel listens again by itself.
- Without wake words the microphone records only after a tap; nothing is
  streamed otherwise. Android's microphone indicator shows while it records.
- **Only your Home Assistant may use it.** When you add the panel, Home
  Assistant sets an encryption key on it (over an encrypted connection, as with
  ESPHome devices). From then on the panel accepts only connections encrypted
  with that key (Noise protocol); before that it shows its name and nothing
  else, and the voice assistant does not run. Settings → Voice shows whether
  the panel is paired. **Forget pairing** removes the key: then remove the
  panel in Home Assistant and add it again (or add it to another Home
  Assistant). Removing the device in Home Assistant removes the key on the
  panel as well. Like any ESPHome device, the first Home Assistant to add it
  sets the key: add the panel soon after switching voice on.
- **Moving from an older WakePanel** (Wyoming, port 10700): the Wyoming
  device in Home Assistant stops working. Delete it there and add the
  discovered ESPHome device instead.

### Wake words

Settings → Voice → **Wake words** (off by default). The microphone then
stays open and the panel itself listens for the wake words chosen in Home
Assistant, with [microWakeWord](https://github.com/kahrendt/microWakeWord)
models (those of ESPHome's voice devices, run with LiteRT): **Hey Jarvis**,
**Okay Nabu** and **Hey Mycroft**. On the device page, *Wake word* and *Wake
word 2* choose up to two; each has its own voice assistant (*Assistant*,
*Assistant 2*), so one wake word can go to a local pipeline and the other to
a cloud or AI one. Android's microphone indicator stays on while the wake
words listen.

- Audio normally leaves the panel only after the wake word, as after a tap,
  and the panel tells Home Assistant which wake word it heard.
- **Second opinion (Home Assistant 2026.12 and later):** with *next-generation
  voice* (Settings → System → Labs) and the *Voice Support* app, Home Assistant
  asks for the 1.5 seconds before each wake word and checks the wake word
  with a much larger model; a false wake-up then ends quietly. It checks Hey
  Jarvis, Okay Nabu and Hey Mycroft. The panel's log says "checks the wake
  word" when Home Assistant asks for it.
- It does not listen while the panel itself speaks (answers, announcements).
- After a detection it waits about 3 seconds before it can trigger again.
- The models were trained on English pronunciation: say the wake word the
  English way. A synthetic German voice scored 0.93 for "Hey Jarvis" against
  a threshold of 0.97 in the tests (see [testing](testing.md)), so a strong
  accent may need a second try.
- It also works while the display is off; the conversation wakes the panel.

### The panel's voice

Home Assistant picks the voice: it is the text-to-speech voice of the
pipeline chosen on the device page. To give only the panel another voice
(say a male one), copy the pipeline under Settings → Voice assistants, set the
voice there, and choose the copy on the panel's device page; everything else
keeps the preferred pipeline. The panel asks for the answer as 16 kHz WAV,
streamed while it is spoken.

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

- Timers ("set a timer for 5 minutes" with the panel ringing), the stop word,
  and a wake word sensitivity setting.
