# Doorbell Intercom (Android, local, push via ntfy or MQTT)

Native Android app for a Reolink PoE doorbell. When someone rings, the phone
shows a full-screen incoming call with the live camera picture. You can talk
to the visitor and open the door – directly from the phone, locally in your
home network, with no vendor cloud in between. Away from home it reaches the
camera through your own WireGuard VPN or, optionally, through Reolink's P2P
service (section 5).

## 1. Features

- **Incoming call on ring**: a full-screen call screen appears, even on a
  locked or switched-off display. The live picture starts muted; after
  **Accept** you hear the visitor and can talk right away. If the phone is
  locked, Accept asks you to unlock first, so the door cannot be opened from
  the lock screen.
- **Live video (and audio)** straight from the camera over RTSP, also on the
  main screen whenever you open the app. Pinch to zoom, optional aspect-ratio
  preservation. Optionally (experimental) over the camera's Baichuan port
  instead of RTSP, with a smaller buffer and so a shorter delay.
- **Reolink P2P** (optional, off by default): away from home without a VPN,
  live picture, audio, talk and the ring snapshot go through Reolink's P2P
  service, the same way the official Reolink app connects. The app picks the
  route by itself: home network first, then VPN, then P2P.
- **Two-way talk** to the visitor through the camera's speaker (Reolink
  Baichuan protocol, about 1 s latency, similar to the official Reolink app),
  with an adjustable software microphone gain.
- **Door opener button**: calls a webhook URL you configure (for example a
  Home Assistant webhook). Tapping it only shows a **"Slide to open the door"**
  bar; the door opens once you slide the knob to the end, so an accidental tap
  does not open it. With TalkBack, a double tap on the bar confirms.
- **Two ways to get the ring**: push via ntfy/UnifiedPush (works from anywhere
  with internet, needs no cloud account) and MQTT (works inside your home
  network even without internet). See section 3.
- **Several phones**: every registered phone rings. When one phone accepts the
  call, the others stop ringing and close the call screen. If one phone
  declines, the others keep ringing.
- **Call-style notification**: the ring notification looks and behaves like an
  incoming phone call (caller "Front door" with the camera snapshot as picture).
  If the full-screen permission is withdrawn (Android 14+), it falls back to a
  normal notification with a large snapshot.
- **Rings as phone calls** (optional, experimental, *Settings → Doorbell*):
  each ring is registered as a call with Android. A phone call during the
  intercom puts it on hold (tap the microphone afterwards to resume), and you
  can answer or hang up from a watch, headset or car. The doorbell audio then
  plays as a call (call volume, speaker by default). On a locked phone, audio
  starts only after unlocking. The rings do not appear in the phone's call log.
- **"Answered by" notice** (optional): the other phones show a short
  notification such as "Doorbell answered by: Pixel 10 Pro".
- **Adjustable ringing time**: 10 to 90 seconds, default 30 seconds. When
  nobody reacts in time, the call screen closes and a quiet **"Missed ring"**
  notification with the time (and the camera snapshot, if loaded) remains.
- **No ringing during a call**: if the doorbell rings again while you are
  talking, the call screen only shows a hint.
- **Ring log with camera picture**: *Settings → Ring log* lists the last 20
  ring events and keeps the camera's still picture of each ring (tap it to
  view it full screen and zoom). The pictures are stored on this phone only,
  are neither backed up nor exported, and are deleted together with the oldest
  log entries or with **Clear**. Can be turned off in *Settings → Doorbell*.
- **Automatic VPN** (optional): away from home, the app can bring up your
  WireGuard tunnel when the doorbell rings and take it down again afterwards.
- **Settings export and import** as a JSON file or by QR code from phone to
  phone (both contain passwords in plain text). The Android backup also restores the settings on a new
  phone; device name, push registration and ringtone stay per device and are
  never exported or backed up, so two phones cannot overwrite each other in
  Home Assistant.
- Starts its background service again after a reboot (once the phone has been
  unlocked for the first time) and after an app update.
- **Setup assistant**: on first start, a step-by-step assistant goes through
  all settings (camera, doorbell, push, more connections) and ends with the
  setup check. It can be started again at any time from the settings.
- **Connection test**: *Settings → Camera → Test connection* checks the login,
  the RTSP path (or the Baichuan picture) and the HTTP snapshot with the values
  just entered, before they are saved, and shows the camera UID for P2P.
- **Setup check**: the start screen, the settings page and the last page of the
  setup assistant point out what is missing for rings to arrive: no way for
  rings configured (neither push nor MQTT), no push distributor app, phone not
  registered with Home Assistant, notifications, full-screen call screen,
  battery optimisation, and for the automatic VPN the WireGuard app and its
  permission. One tap opens the matching setting or app store page.
- **Tablets and foldables**: phones stay in portrait. On large screens, where
  Android 16 ignores the portrait lock, the app also works in landscape: the
  settings stay a readable column in the middle, the door slider keeps a
  comfortable length, and turning the device keeps video and talk running.
- **Input checks**: addresses, ports and URLs are checked while you type; a
  note below the field says what is wrong (for example `http://` in the camera
  address or a port above 65535).

## 2. Requirements

- A **Reolink doorbell** (or camera) in your local network with RTSP (port
  554) and Baichuan (port 9000) access. Both are enabled by default on Reolink
  devices. Use the same credentials as in the Reolink app.
- An **Android phone with Android 8.0 or newer**. The app needs the microphone
  and notification permissions. On recent Android versions the full-screen
  notification permission must be allowed so the call screen can appear over
  other apps.
- **Home Assistant** that detects the doorbell press (a binary sensor or an
  automation). It tells the phones when someone rings.
- For the **ntfy push** (section 3): the **ntfy app** on every phone, and the
  **AppDaemon add-on** in Home Assistant.
- For the **MQTT path** (section 3): an **MQTT broker** in your network, for
  example Mosquitto, which Home Assistant can publish to.
- Optional, for the VPN feature: the **WireGuard app** with a tunnel to your
  home network.
- Optional, for P2P: the camera must be online with Reolink's P2P service
  enabled (it is by default, and the official Reolink app uses it).
- Recommended on every phone: **turn off battery optimisation** for this app
  (Settings → Apps → Battery → Unrestricted). Some manufacturers (Samsung,
  Xiaomi and others) have additional battery managers; allow autostart and
  background activity there too. The ntfy app needs the same exception.

## 3. How the ring reaches the phone

The app supports two ways. They can be used together.

### ntfy (UnifiedPush) – works from anywhere

Home Assistant sends a small HTTP request to an address that belongs to the
phone. The **ntfy app** on the phone receives it and hands it to this app,
which opens the call screen. No Firebase or Google Cloud project and no server
of your own is required.

- Each phone gets its own endpoint URL from ntfy (for example
  `https://ntfy.sh/upAbc123…`). The app reports it to Home Assistant by itself.
- With the public server ntfy.sh, the server operator can see metadata (topic
  and time). With encryption set up (4.2, package `cryptography`), the content
  is end-to-end encrypted (Web Push, RFC 8291) and the app rejects unencrypted
  pushes, so knowing the endpoint URL is no longer enough to fake a ring.
  Without encryption the endpoint URL is the secret: whoever knows it can make
  the phone ring. You can also host ntfy yourself and point the ntfy app at
  your server.
- ntfy from the Play Store keeps a connection to the server. If ntfy is
  stopped by the system (battery optimisation), the server rejects the push
  and nothing rings, so check that exception first if a ring does not arrive.

### MQTT – works in the home network, even without internet

Home Assistant publishes a message on an MQTT topic. The app listens for it in
a background service with a permanent notification.

- To save battery, MQTT is paused while the phone has internet access, because
  the ntfy push is used then. When the phone is in a Wi-Fi network **without
  internet**, the app connects to your local broker after about 10 seconds and
  binds to that Wi-Fi. Without bound Wi-Fi, local traffic would be routed over
  mobile data. If the broker cannot be reached there after three attempts (for
  example the Wi-Fi of a car or of a device in setup mode), that Wi-Fi is not
  treated as your home network: the app releases the binding, and the ring
  comes via push over mobile data.
- Once connected, the app reconnects to the broker on its own after an
  interruption (for example while Home Assistant restarts), waiting a little
  longer after each failed attempt (up to 5 minutes).
- If no ntfy registration URL is configured, MQTT stays connected permanently.
- With the switch **MQTT fallback** in the settings turned off, there is no
  background service and no permanent notification; the ring comes via ntfy
  only.

## 4. Home Assistant setup

### 4.1 MQTT

Extend your existing doorbell automation with an MQTT publish action:

```yaml
action:
  - service: mqtt.publish
    data:
      topic: "doorbell/ring"
      payload: >-
        {"type": "doorbell_ring", "id": "{{ trigger.to_state.last_changed.isoformat() }}"}
      qos: 1
```

The topic must match the **Topic** field in the app settings. Do not publish
with `retain: true`: the app ignores retained messages, otherwise every
reconnect would ring again.

The `id` identifies the ring. The AppDaemon app (4.2) sends the same value
(`last_changed` of its `trigger_entity`), so the automation must be triggered by
a state trigger on that same entity. With it the app shows a ring that arrives
over both paths exactly once, still rings for a second press shortly after,
and "answered" on another phone only ends that one ring. Any other payload (for
example the old `"ring"`) still rings; the app then treats everything within
15 seconds of the first arrival as the same ring.

When one phone accepts, phones reached only over MQTT stop ringing only if the
AppDaemon app (4.2) also publishes "answered" over MQTT: set `mqtt_topic` in its
`apps.yaml` entry to the same topic (for example `doorbell/ring`). It then
publishes `{"type": "doorbell_answered", "answered_by": "<device name>", "id":
"<ring id>"}` there (not retained); the phone that accepted ignores its own
message. Set it only once every phone runs an app version newer than 1.0.4:
older versions treat any message on the topic as a ring. A phone reports that it
accepted only if a registration URL is entered.

### 4.2 ntfy push via AppDaemon

1. Install the **AppDaemon** add-on in Home Assistant. For encrypted pushes
   (recommended), add the package `cryptography` in the add-on configuration:

   ```yaml
   python_packages:
     - cryptography
   ```

   Without it everything works as before, only unencrypted; the AppDaemon log
   then shows a warning.
2. Copy `tools/homeassistant/appdaemon/doorbell_push.py` to the add-on's `apps`
   folder (`/addon_configs/a0d7b954_appdaemon/apps/` for the official add-on).
3. Add this to `apps.yaml` (the same example is at the top of the script):

   ```yaml
   doorbell_push:
     module: doorbell_push
     class: DoorbellPush
     trigger_entity: binary_sensor.doorbell_visitor   # your doorbell sensor
     # Optional:
     devices_file: /config/doorbell_devices.json   # default
     secret: a-long-random-secret                  # endpoint then requires ?key=...
     mqtt_topic: doorbell/ring                     # also send "answered" over MQTT (see 4.1)
   ```

   `trigger_entity` is the binary sensor that turns `on` when someone rings.
   Set a `secret`: without it anyone in your network can register devices,
   learn when the doorbell rings or silence other phones. The AppDaemon log
   shows a warning while no secret is set.
4. Install the **ntfy app** on every phone (Play Store or F-Droid).
5. In the app: **Settings → Push settings**, enter the **registration URL**

   ```
   http://<HA-IP>:5050/api/appdaemon/doorbell_devices?key=<secret>
   ```

   and a **device name** (default: the phone model with a random suffix; the
   name is not part of exported settings). Leave the page to save. The app registers with ntfy
   (Android asks which distributor to use if several are installed) and reports
   its endpoint to Home Assistant at start and after saving. **Report now**
   ("Jetzt melden") does it immediately and shows the result in a short pop-up,
   including whether pushes are encrypted. Along with the endpoint the app sends
   its Web Push keys; once Home Assistant confirms encryption, the app ignores
   unencrypted pushes (logged as "unencrypted, discarded" / "unverschlüsselt,
   verworfen" in the ring log).

`notify.mobile_app` does not replace this: it goes to the Home Assistant
Companion app, not to this app.

The device list is stored in `doorbell_devices.json` in the AppDaemon folder and
contains the endpoint URLs in plain text. Treat it like a password.

#### Test the ring

Without pressing the real doorbell, send this request to make all registered
phones ring:

```
curl -X POST -H "Content-Type: application/json" -d '{"action": "ring"}' \
     "http://<HA-IP>:5050/api/appdaemon/doorbell_devices?key=<secret>"
```

For a single phone, use `python3 tools/homeassistant/send_doorbell_push.py
--endpoint <endpoint URL>`. The endpoint URL is in `doorbell_devices.json`.
This sends an unencrypted push, so it only rings on a phone without confirmed
encryption. The AppDaemon log shows one line per phone that was pushed to.

#### Several phones

Every phone enters the same registration URL and its own device name. When the
doorbell rings, all registered phones are pushed. When one phone accepts, the
others are told to stop ringing. Renaming a phone replaces its old entry (same
endpoint URL) instead of adding a second one.

#### Removing phones

- **On the phone:** Settings → Push settings → **Unregister** ("Abmelden"). This
  removes the name under which the phone was last registered. The phone stays
  unregistered until you tap **Register now** again or change the URL or the
  device name.
- **From Home Assistant** (for example for a lost phone):

  ```
  curl "http://<HA-IP>:5050/api/appdaemon/doorbell_devices?key=<secret>"
  curl -X POST -H "Content-Type: application/json" \
       -d '{"device": "Old phone", "action": "unregister"}' \
       "http://<HA-IP>:5050/api/appdaemon/doorbell_devices?key=<secret>"
  ```

  The first call lists the devices (endpoint URLs are shortened). AppDaemon only
  allows GET and POST on endpoints, so removing also works with POST.
- **Automatically:** if the push server reports an endpoint as gone (HTTP 404 or
  410), AppDaemon removes the device on the next ring.

### 4.3 Door opener (optional)

The **Open door** button sends an HTTP POST to the **webhook URL** in the
settings. Create a webhook automation in Home Assistant that opens the door, for
example:

```yaml
trigger:
  - platform: webhook
    webhook_id: open_front_door
    allowed_methods: [POST]
    local_only: true
action:
  - service: lock.unlock          # or switch.turn_on, button.press, ...
    target:
      entity_id: lock.front_door
```

and enter `http://<HA-IP>:8123/api/webhook/open_front_door` in the app.

## 5. Setting up the app

The app is available in English and German and follows the phone's language,
including the ring log: each entry is written in the language set when it was
logged (older entries keep their language). Button and field names below are
the English ones, with the German label in brackets where it matters.

On first start, the **setup assistant** ("Einrichtungsassistent") opens and
goes through the camera, doorbell, push and connection settings page by page
(**Next** / **Back**, "Weiter" / "Zurück"). Each page is saved when you move
on; leave anything you don't need empty. The last page asks for the microphone
and notification permissions and lists what is still missing (setup check).
If another phone is already set up, skip the assistant and copy the settings
with the QR code instead (see Backup below). You can start the assistant again
at any time: it is the first entry of the settings page. Existing
installations that already have a camera address do not see it automatically
after an update.

The start screen shows the live picture of the camera and a **Talk** button
("Sprechen"). Tap the three dots in the top right corner for the settings
("Einstellungen"). The settings page lists these sub-pages:

- **Camera**: IP address, user name and password (used for video over RTSP,
  port 554, and for talking over Baichuan, port 9000). Change the RTSP path if
  it differs from `h264Preview_01_main` (for example `h264Preview_01_sub` for
  the substream with less bandwidth). Turn on **keep aspect ratio** if the
  picture looks stretched. The microphone gain raises the volume of your voice
  at the doorbell. **Live picture over the Baichuan port instead of RTSP**
  (experimental) uses a smaller buffer than RTSP; the ring snapshot then also
  comes over Baichuan. The Baichuan port defaults to 9000.
  **Test connection** ("Verbindung testen", at the bottom) checks the
  values entered above right away, in the home network or over VPN: login on
  the Baichuan port (and the camera UID), the RTSP path, or with Baichuan video
  a picture over Baichuan, and the HTTP snapshot used for the ring picture.
- **Doorbell** ("Klingel"): how long the phone rings (10–90 s), the ringtone
  and whether to ring in silent mode, and whether to save the camera picture
  of each ring in the ring log (on by default).
- **Push settings** ("Push-Einstellungen"): registration URL and device name
  (section 4.2), the MQTT fallback (broker address, port, optional
  credentials, topic) and whether to be notified when another phone answers.
- **More connections** ("Weitere Verbindungen"): the door opener webhook URL
  from section 4.3, the VPN (WireGuard) switch and tunnel name, and Reolink
  P2P (both below).
- **Ring log** ("Klingel-Protokoll"): the last 20 ring events with the camera
  picture of each ring, **Copy** (as text) and **Clear** (entries and
  pictures).
- **About / Licenses** ("Über / Lizenzen"): the app's license (GPLv3) and
  third-party notices.

The settings page also has **Backup** ("Sicherung") to export and import all
settings as a file, or to show a QR code on one phone and scan it on another.

There is no Save button: changes in a sub-page are saved when you leave it
(arrow in the top left or back gesture), and a short message confirms it.
Invalid addresses, ports and URLs get a red note below the field; an invalid
port is not saved (the previous one stays). Then grant the microphone and
notification permissions when asked, and turn off battery optimisation for the
app. Whatever is still missing appears at the top of the settings page under
**Setup check** ("Einrichtung prüfen"); tap an entry to fix it.

### VPN over WireGuard (optional)

Away from your Wi-Fi, the app can bring up your WireGuard tunnel to the home
network by itself:

- **When the doorbell rings** and **when you open the app**: if the camera is not
  reachable (test on port 554) and no VPN is running, the app starts the tunnel
  and shows the live picture afterwards.
- **When you hang up or leave the app**, it takes the tunnel down again, but only
  if it started it. A VPN that was running before stays on. As a safety net, an
  alarm disconnects the tunnel after about 15 minutes at the latest in case the
  system ended the app in between (Android may delay this by a few minutes).

One-time setup:

1. In the WireGuard app, enable **Allow remote control apps** under Settings.
   Without this option WireGuard silently ignores the commands.
2. Set the battery for WireGuard to **Unrestricted** (Settings → Apps → WireGuard
   → Battery). Without this exception Android forbids the background WireGuard
   app to start its VPN service and the tunnel never comes up at a ring.
3. Allow the app to control WireGuard: when you turn the switch on or save, the
   app asks for the WireGuard permission `CONTROL_TUNNELS` (WireGuard must be
   installed). Confirm it.

Then in the app settings (card **VPN (WireGuard)**) turn on **Bring up VPN
automatically on ring** and enter the **tunnel name exactly as it is called in
WireGuard** (case-sensitive).

Notes:

- The tunnel's `AllowedIPs` must include the network of the camera, and ports
  554 (RTSP) and 9000 (Baichuan) must be reachable through the tunnel.
- Android allows only one VPN at a time; another running VPN is replaced by the
  WireGuard tunnel.
- Away from home, the live picture appears about 1–2 s later because the tunnel
  has to come up first (it waits at most 10 s, then the live picture reports a
  connection error).

### Reolink P2P (optional)

Without a VPN, the app can reach the camera through Reolink's P2P service. In
*More connections*, card **Reolink P2P**:

1. Turn on **Use Reolink P2P when the camera is not directly reachable**.
2. The **camera UID** is read automatically the next time the phone is in the
   home network (live picture, a ring or leaving the settings page). You can
   also type it in; it is printed on the camera's label and shown in the
   Reolink app.
3. **Allow forwarding through Reolink servers** (on by default): if no direct
   connection between phone and camera is possible, the data is relayed by a
   Reolink server. On mobile networks this is almost always needed.

How it behaves:

- At home the camera is reached directly as before; P2P is only used when it
  is not reachable. The app tries both in parallel and takes the first
  connection that works. With the automatic VPN turned on, the WireGuard
  tunnel is brought up first and P2P is only used if the camera is still not
  reachable.
- Over P2P the live picture runs over Baichuan (RTSP is not available there),
  always as the substream (smaller picture, less data). The status line shows
  the route: "Verbunden über Reolink-P2P (direkt)" or "(Reolink-Server)".
- When the doorbell rings, the connection is set up already while it rings,
  so the picture appears quickly after Accept. Setting up takes about 1 s.
- If the connection drops (for example when switching between Wi-Fi and
  mobile data), the app reconnects by itself.
- "Silent when not reachable" does not apply while P2P is on, because the
  camera is then reachable from anywhere.

Privacy: the Reolink servers learn the camera UID, the phone's IP address and
when you connect. With relay, the camera data passes through their servers;
the Baichuan login uses a challenge (the password is never sent) and the data
is AES-encrypted with a key derived from the password, but this is weaker than
your own VPN. If that matters to you, leave P2P off and use WireGuard.

## 6. Known pitfalls

- **Baichuan protocol details**: Reolink's Baichuan protocol is not officially
  documented. The implementation in `baichuan/` is a port of `reolink_aio`
  (MIT), which itself builds on `neolink` (AGPL-3.0); see
  [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). It may break with future
  firmware updates. The same applies to Reolink's P2P protocol (ported from
  neolink).
- **P2P does not connect**: the status line says whether the Reolink servers
  were unreachable, the camera is not registered there (camera offline, P2P
  disabled in the camera, or wrong UID) or the connection to the camera failed
  (allow forwarding through Reolink servers).
- **RTSP path varies by camera model**: `h264Preview_01_main` is the usual main
  stream path on Reolink cameras but can differ; it can be changed in the
  settings.
- **Doze and background killing**: some Android vendors have aggressive battery
  managers; set an exception for autostart and background activity there.
- **Ring does not arrive via ntfy**: make sure the ntfy app is running, is exempt
  from battery optimisation, and has a subscription for the app (it appears in
  the ntfy app's list). The push server answers HTTP 507 ("without
  previously active subscriber") when ntfy is not connected.
- **"It did not ring"**: *Settings → Ring log* lists the last 20 ring events
  with time, path (push or MQTT) and outcome (shown, duplicate ignored, missed,
  accepted, …). If a ring is missing there, it never reached the phone. If a
  "call shown" ("Anruf angezeigt") entry has no picture, the camera could not
  be reached over HTTP when it rang (or saving pictures is turned off).

## 7. Building from source

Requirements: a recent Android Studio. The Gradle wrapper is part of the
repository; Gradle runs on JetBrains Runtime 25 and downloads it itself if it
is missing (`gradle/gradle-daemon-jvm.properties`).

1. Open this folder in Android Studio (**File → Open**).
2. Build and run the `app` module. The **debug** build installs next to the
   release build (application ID suffix `.debug`, red name suffix and a red
   icon with a hammer). Their settings are separate.
3. For a signed **release** build, put the signing values in
   `~/.gradle/gradle.properties` (not in the repository): `intercomStoreFile`
   (or `releaseStoreFile`), `intercomStorePassword` (or `releaseStorePassword`),
   `intercomKeyAlias`, `intercomKeyPassword`. Without any of them the release
   APK is built unsigned (for example for F-Droid); if only some are set, the
   release build fails and names the missing ones.

Release builds are shrunk with R8 (`app/proguard-rules.pro`), which also
removes debug log lines. Keep `app/build/outputs/mapping/<variant>/mapping.txt`
of every published release to read its crash stack traces.

Dependency versions are in `gradle/libs.versions.toml`. The version is set
once as `appVersion` in `app/build.gradle.kts`; the version code follows from
it (`major * 1000 + minor * 100 + patch * 10`, so 1.0.1 is 1010).

### Tests

```
./gradlew :app:testFreeDebugUnitTest            # unit tests (JVM and Robolectric)
./gradlew :app:lintFreeDebug                    # lint, fails on errors (exceptions: app/lint.xml)
python3 -m unittest discover -s tools/homeassistant/tests   # AppDaemon app
```

The unit tests cover the Baichuan protocol (encryption and ADPCM against
reference values computed independently in Python, header parsing, media
parsing and playback timing), the P2P layer (packet format against captures
from neolink, the reliability layer, discovery against fake Reolink servers),
settings
export/import and migration, the call state (deduplication, timeout, ring
during a call) and the catch-up logic of the live picture. They need no
device. The AppDaemon tests need neither AppDaemon nor pytest.

A few tests talk to a real camera (`BaichuanLiveTest`, `BaichuanP2pLiveTest`).
They are skipped unless `~/.config/doorbell-intercom/camera-test.properties`
exists with the camera's address and credentials.

The push uses the UnifiedPush connector library
(`org.unifiedpush.android:connector` from Maven Central). No Google Services
plugin or `google-services.json` is needed.

## 8. Architecture

- **Video (+ audio if the camera offers it in the RTSP stream)**: directly over
  RTSP from the camera (`DirectRtspClient.kt`, Google's official `media3`/ExoPlayer
  RTSP module – an open standard, no reverse engineering).
- **Talk (speaking to the doorbell)**: Reolink's proprietary Baichuan protocol
  (`baichuan/` package) – login, talk session, IMA-ADPCM audio frames. Latency
  about 1 s, comparable to the official Reolink app. Details and sources are in
  the comments of `baichuan/BaichuanTalkClient.kt`.
- **Baichuan connection**: one shared, logged-in connection (`BcConnection`,
  `BcConnectionPool`) serves live picture, talk and snapshot. `CameraConnector`
  opens it over TCP (home network or VPN) and, if enabled, in parallel over
  Reolink P2P (`baichuan/p2p/`: UDP packet format, a reliability layer with
  acks and resends, and discovery via Reolink's register and relay servers).
  Above the transport it is the same Baichuan protocol.
- **Live picture over Baichuan** (`BaichuanLiveClient`): H.264 is decoded with
  MediaCodec into the player's TextureView and paced by the camera timestamps;
  AAC audio plays through an AudioTrack. Used when enabled in the settings or
  when the camera is only reachable over P2P.
- **Ring trigger**: started by Home Assistant. With internet the ring comes via
  ntfy/UnifiedPush (`DoorbellPushService.kt`) and MQTT is paused to save battery.
  In a Wi-Fi network without internet the app connects to the local MQTT broker
  after about 10 s and binds to that Wi-Fi (`DoorbellForegroundService.kt`).
  Both ways end in `CallController`, which holds the call state (idle,
  ringing, active) and shows the call screen once per ring: by ring ID if Home
  Assistant sends one (section 4.1), otherwise everything within 15 s of the
  first arrival counts as the same ring.
- **Push registration**: the app reports its UnifiedPush endpoint to the AppDaemon
  app (`PushRegistrar.kt`); AppDaemon (`tools/homeassistant/appdaemon/doorbell_push.py`)
  stores the device list and sends the HTTP POST to every endpoint, encrypted
  per RFC 8291 if the phone sent its Web Push keys and `cryptography` is installed.
- **System call (optional, experimental)**: `TelecomBridge.kt` registers each
  ring as a self-managed call with Android (androidx.core:core-telecom) and keeps
  it in step with `CallController`.
- **VPN (optional)**: the app starts and stops the WireGuard tunnel by intent
  (`WireGuardTunnel.kt`).

### Project structure

```
app/src/main/java/de/kleinabersmart/doorbellintercom/
  AppConfig.kt                   Settings (SharedPreferences)
  MainActivity.kt                Start screen: live picture + talk
  SettingsActivity.kt            Settings screen
  SetupWizard.kt                 Setup assistant: order of the pages, first start
  SetupWizardActivity.kt         First page of the setup assistant (SetupCheckActivity: last page)
  SystemCheck.kt                 Setup check: what is missing for rings to arrive, and where to fix it
  CameraConnectionTest.kt        "Test connection" on the camera page (RtspProbe.kt: RTSP DESCRIBE)
  DoorbellForegroundService.kt   Watches Wi-Fi, MQTT without internet, triggers the call screen
  DoorbellApp.kt                 Application with the small AppContainer (process-wide objects)
  CallController.kt              Call state (idle/ringing/active), dedup, timeout, missed ring
  IncomingCallActivity.kt        Full-screen call UI with accept/decline, follows CallController
  IncomingCallNotifier.kt        Ring (CallStyle), missed, answered-elsewhere and not-reachable notifications
  TelecomBridge.kt               Optional: ring as a call in the Android telecom system
  SlideToConfirmView.kt          "Slide to open the door" confirmation
  RingLogActivity.kt             Settings page with the ring log
  RingSnapshotStore.kt           Camera pictures of the ring log (no-backup storage) and the log entry format
  LiveViewController.kt          Shared live picture: VPN first, then RTSP or Baichuan
  LiveStream.kt                  Common interface of the two live picture clients
  DirectRtspClient.kt            Video directly over RTSP (ExoPlayer/media3)
  BaichuanLiveClient.kt          Video over Baichuan (LAN or P2P), reconnects on its own
  CameraSnapshot.kt              Ring snapshot over HTTP, Baichuan as fallback
  CameraErrors.kt                User-facing texts for connection errors
  MqttClientWrapper.kt           MQTT client wrapper
  DoorbellPushService.kt         Push receiver (UnifiedPush)
  PushRegistrar.kt               Registers the endpoint with Home Assistant (AppDaemon)
  WireGuardTunnel.kt             Brings the WireGuard tunnel up/down on demand (intent to the WireGuard app)
  BootReceiver.kt                Restarts the service after a reboot or an app update
  WindowInsetsExt.kt             Helpers for edge-to-edge insets
  baichuan/
    BcConnection.kt              Logged-in connection, message routing by number and command
    BcConnectionPool.kt          Shared connection; CameraConnector races LAN against P2P
    BcTransport.kt               Byte stream below Baichuan (TCP)
    BcWire.kt, BcXml.kt          Header format and XML bodies
    BcMedia.kt                   BcMedia packet parser (video/audio frames)
    BcPlayback.kt                NAL units, playout clock, ADTS header
    BcVideoRenderer.kt           H.264 decoding (MediaCodec)
    BcAudioPlayer.kt             AAC decoding and playback
    BaichuanVideoStream.kt       Starts and stops the live stream
    BaichuanSnapshot.kt          Still picture over Baichuan
    CameraAccess.kt              Address, credentials, UID and P2P options
    BaichuanTalkClient.kt        Talk session commands
    BaichuanTalkSession.kt       Connects microphone capture to the client
    BaichuanCrypto.kt            AES/XOR encryption of the protocol
    BaichuanAdpcm.kt             IMA-ADPCM encoder + BcMedia framing
    p2p/
      BcUdp.kt                   P2P packet format (discovery, ack, data)
      BcUdpSession.kt            Reliability layer (acks, resends, heartbeat)
      P2pDiscovery.kt            Finds the camera via Reolink's servers (direct or relay)
      P2pXml.kt                  Discovery messages
      UdpBcTransport.kt          BcTransport over P2P
app/src/test/                    Unit tests (JUnit, Robolectric)
tools/homeassistant/
  appdaemon/doorbell_push.py     AppDaemon app: device list, registration endpoint, push
  tests/test_doorbell_push.py    Tests for the AppDaemon app (unittest)
  send_doorbell_push.py          Test script: ring a single endpoint
```

## 9. License

This project is free software, licensed under the **GNU General Public License
version 3** (GPLv3); see [LICENSE](LICENSE).

It contains code ported from [reolink_aio](https://github.com/starkillerOG/reolink_aio)
(MIT License) and from [neolink](https://github.com/QuantumEntangledAndy/neolink)
(AGPL-3.0-or-later; these files keep their license, section 13 of both
licenses permits the combination) and uses third-party libraries under the Apache License 2.0
(AndroidX, Material Components, media3, HiveMQ MQTT client, UnifiedPush
connector, kotlinx.coroutines). Copyright notices and license texts are in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and in the app under
**Settings → About / Licenses**.

This project is not affiliated with Reolink.
