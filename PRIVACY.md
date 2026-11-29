# Privacy

WakePanel uses the camera to notice when someone is in the room. In detail:

- **Camera frames stay on the device.** A few low-resolution frames per second
  are analysed in memory and discarded right away. Nothing is stored, nothing
  is sent anywhere, and there is no live preview stored or shared. Only the
  brightness (luma) of the frames is used.
- **Network:** the app connects only to the dashboard URL, the update source
  and, if you switch on the Home Assistant connection, the MQTT broker you
  configure. To the broker it sends presence (yes/no), room light events, the
  light sensor's lux, battery, display state and system values (storage,
  memory, Wi-Fi signal, IP address, versions); never camera images. There are
  no analytics, no crash reporting services, no ads, no accounts.
- **Light sensor:** read for detecting lights switching on or off; not stored.
- **Settings** (dashboard URL, timeouts, a salted hash of the settings PIN,
  the MQTT password encrypted with a key in the Android keystore) are stored
  locally in the app's private storage and are excluded from Android backups.
- **Visible indicators:** Android shows its camera indicator and WakePanel
  shows a persistent notification while presence detection runs. Both are
  intentional and cannot be hidden.

The web page you open (for example Home Assistant) has its own privacy terms.
