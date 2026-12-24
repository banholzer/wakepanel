# Privacy

WakePanel uses the camera to notice when someone is in the room. In detail:

- **Camera frames stay on the device** unless you switch on camera pictures.
  A few low-resolution frames per second are analysed in memory and discarded
  right away; only their brightness (luma) is used. Nothing is stored.
- **Camera pictures (off by default):** when you switch them on, the panel
  serves a password-protected MJPEG stream and snapshot on the local network,
  and/or sends a picture to your MQTT broker on motion. Pictures are encoded
  only while someone watches or a picture is due, and kept in memory only.
  The settings' event log records each stream viewer.
- **Network:** the app connects only to the dashboard URL, the update source
  and, if you switch on the Home Assistant connection, the MQTT broker you
  configure. To the broker it sends presence (yes/no), room light events, the
  light sensor's lux, battery, display state and system values (storage,
  memory, Wi-Fi signal, IP address, versions); camera pictures only if you
  switch them on (see above). There are
  no analytics, no crash reporting services, no ads, no accounts.
- **Light sensor:** read for detecting lights switching on or off; not stored.
- **Microphone (voice assistant, off by default):** records only after a tap
  on the microphone button, until Home Assistant detects the end of the
  sentence (at most 15 seconds), and sends that audio only to your Home
  Assistant over the local network. Nothing is stored on the panel.
- **Wake word (off by default):** when you switch it on, the microphone stays
  open and the audio is analysed in memory on the panel for "Hey Jarvis";
  only after the wake word is audio sent to Home Assistant, as after a tap.
  Android shows its microphone indicator meanwhile.
- **Microphone for the dashboard page:** only while a camera popup from Home
  Assistant is open and you tap its talk button, the page at your dashboard
  address gets the microphone, to send your voice to that camera. WakePanel
  itself does not record or store it.
- **Settings** (dashboard URL, timeouts, a salted hash of the settings PIN,
  the MQTT and stream passwords encrypted with a key in the Android keystore) are stored
  locally in the app's private storage and are excluded from Android backups.
- **Visible indicators:** Android shows its camera indicator and WakePanel
  shows a persistent notification while presence detection runs. Both are
  intentional and cannot be hidden.

The web page you open (for example Home Assistant) has its own privacy terms.
