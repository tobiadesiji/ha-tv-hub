<p align="center"><img src="docs/logo.svg" alt="HA TV Hub for Home Assistant" width="480"></p>

# HA TV Hub

HA TV Hub is a free, open-source app for Android TV and Google TV. Launch your favourite
apps, adjust the lights and preview a camera with the TV remote. Use it as an ordinary TV app
or choose to make it your home screen. Every feature is free, including use on multiple TVs.

[Set up with a phone](#install) · [Quick controls](#quick-controls) · [Try the pilot checklist](docs/tv-pilot.md)

> **Unofficial.** HA TV Hub is a community app for Home Assistant. It is not affiliated with or endorsed
> by Home Assistant or the Open Home Foundation.

## What you get in Home Assistant

To add each TV as a device in Home Assistant, choose one of two integrations (setting `integration`):

- **ESPHome (default, recommended):** the app speaks the ESPHome native API on port 6053 and announces
  itself over mDNS, so Home Assistant's built-in ESPHome integration discovers it under
  **Settings → Devices & services → Discovered**. No broker, no login. The connection is
  **encrypted**: when Home Assistant first connects it creates a key and hands it to the TV over a
  temporary encrypted channel (the same way it sets up new ESPHome devices), so there's nothing to copy.
  The admin page's Device tab can show the key, or create one to paste into Home Assistant by hand.
- **MQTT:** MQTT discovery through your broker (`integration: mqtt`, or `both`).

ESPHome adds **remote-control buttons** (D-pad, OK, back, home, play/pause, next/previous, rewind,
fast forward, volume, mute) and these actions for automations and scripts:

| Action | Fields |
|---|---|
| `esphome.<tv>_send_key` | `key`: up, down, left, right, select, back, home, play_pause, next, previous, rewind, fast_forward, volume_up, volume_down, mute, settings |
| `esphome.<tv>_type_text` | `text`: typed into the focused text field (search boxes) |
| `esphome.<tv>_launch_app` | `app`: label or package name |
| `esphome.<tv>_open_url` / `_open_dashboard` | `url` / `path` |
| `esphome.<tv>_notify` | `title`, `message`, `duration` |
| `esphome.<tv>_show_camera` | `stream` (a go2rtc stream name, or a camera entity such as `camera.front_door`), `title`, `duration` |
| `esphome.<tv>_command` | `json`: any JSON command below |

Pop-up button presses also fire a Home Assistant event, `esphome.tvhub_notification_action`, with
`event_type`, `action`, `tag` and `tv` (allow the device to perform Home Assistant actions in the
ESPHome device options for this).

D-pad keys use the accessibility service's global actions (Android 13+); media keys go to the active
media session; volume follows HDMI-CEC where the device supports it. No ADB needed.

With MQTT the entities are:

| Entity | What it does |
|---|---|
| `sensor.<tv>_foreground_app` | App in front (label; package as an attribute) |
| `binary_sensor.<tv>_screen` | Screen on / off |
| `switch.<tv>_screensaver` | Start / stop the screensaver |
| `number.<tv>_volume` | Media volume 0–100 % |
| `select.<tv>_launch_app` | Open any installed app |
| `select.<tv>_dashboard` | Open one of the dashboards from the launcher config |
| `text.<tv>_open_url` | Open any web page full screen |
| `notify.<tv>_notify` | Simple pop-up message |
| `event.<tv>_notification_action` | Fires when a pop-up button is pressed or dismissed |
| `button.<tv>_home / _back / _reload / _close_overlays` | Remote-style actions |

`<tv>` is the node id you give the TV (for example `living_room_tv`).

### Turning the TV on and off

The **Power** switch requests standby or wake. Sleeping the box needs Accessibility.
On Android 14 or newer, open **Settings → Permissions → Turn the TV on** in the hub.
The app tries the device’s special access screen, then the broader list. If the TV omits
this option, HA TV Hub can still try to wake the screen through an Android activity.
Firmware may block wake requests or background activity starts.

On a Chromecast, check HDMI-CEC on the TV and streaming device. The Chromecast must
remain powered and reachable while the TV sleeps. **Stay connected in standby** is on
by default and uses extra standby power. Test waking the box and the display separately.

### Pop-ups from the device page

Type into **Pop-up message** (and optionally **Pop-up title**) on the TV's device page or a dashboard and
press Enter: it shows on the TV for **Pop-up duration** seconds. **Show pop-up** shows it again, and
**Close pop-ups** clears it. For buttons, images and actions use `esphome.<tv>_notify` or the `notify`
command.

### Cameras

The **Show camera** select lists Home Assistant's cameras; picking one pops it up on the TV until you
choose *None* or press **Close camera** (both work from dashboards and automations). **Show camera**
shows the camera picked last (or the first one). Each camera plays
from go2rtc over RTSP when go2rtc (port 1984 on the Home Assistant host, as with Frigate) has a stream of
the same name, which has the least delay; otherwise from Home Assistant's own HLS stream. The list
refreshes every 10 minutes.

### Media player and remote buttons

- **Media player** (`media_player.<tv>_media`): play, pause, stop, volume, mute, and **play media on the
  TV** from Home Assistant (radio, TTS, local media, browse media sources), including announcements that
  duck whatever is playing. With *Notification access* it follows what any app is playing, sends
  play/pause straight to that app, and fills the **Media title / artist / app** sensors. (ESPHome media
  players can't carry artwork or next/previous; the remote buttons above cover skipping.)
- **Remote buttons as triggers:** turn on *Send remote button presses to Home Assistant* (admin page →
  Device). Every press then appears on the **Remote button** event entity as `<button>_press`,
  `<button>_double_press` or `<button>_long_press`, and as an `esphome.tvhub_remote_button` event
  (`button`, `action`, `tv`). Buttons you *take over* (say the colour buttons) only go to Home Assistant:

  ```yaml
  triggers:
    - trigger: state
      entity_id: event.living_room_tv_remote_button
      attribute: event_type
      to: red_long_press
  actions:
    - action: light.toggle
      target: { area_id: living_room }
  ```

## Install

The steps below describe this branch. Check the release notes for the features in the published
[GitHub beta](../../releases/tag/dev). Google Play distribution is in preparation.

1. On a TV that allows APK installation, download the release-signed APK using the TV browser or
   transfer the file from your phone. Use the TV's file manager to open it. If prompted, allow
   installation for that source and switch that permission off afterwards. Only install builds from
   a source you trust. No computer, developer mode or ADB is needed for basic use.
2. Open **HA TV Hub**. Choose **Use apps only** to try the launcher, or select **Pair with phone**.
   Keep the TV and phone on the same trusted network. Scan the QR code within ten minutes.
3. Choose your own server from the nearby suggestions or enter it manually. Use an address both devices can reach, including
   the scheme and port. Check that the address on the TV matches, select **Connect**, then complete
   Home Assistant sign-in on the phone. The TV creates a long-lived token you can revoke under your
   Home Assistant profile's **Security** section.
4. Choose **Finish without remote control** to use the launcher, dashboards and room controls.
   For control in the other direction, choose ESPHome and accept the discovered TV in Home Assistant.
   MQTT is available if you already use a broker. You can change this later on the admin page.
5. Choose a room to preview and add up to eight supported controls and its cameras, or skip this step.
   Your existing tiles stay in place. Select **Open hub**. Try a light with OK and hold OK on an app
   to add it to Favourites. Back exits ordinary app mode.

Use **Room setup** or **Settings → Run setup** to return to these steps. Use **Settings → Pair with
phone** to change the Home Assistant server. Review the saved layout and revoke old tokens if you
change accounts or servers. Optional features can be enabled at the end of setup.

### Quick controls

Open **Quick controls** in the launcher with no special access. The panel uses the launcher's
supported tiles. Press OK to operate a control, use Left and Right on a dimmable light or thermostat,
or select a camera for a muted preview. Back closes the panel.

For use over another app, enable the optional accessibility service and choose a compatible colour
or Menu key in **Settings → Panel shortcut**. The selected key will be used by the hub. Alternatively,
grant **Display over other apps** if available and send `{"action":"quick_controls"}` through
ESPHome or MQTT. Some remotes reserve keys and some TVs or video apps block overlays. In that case,
open the panel from the launcher. Enabling the Home button override is a separate choice.

### Cameras and Frigate

Open **Cameras** from the launcher after pairing. The TV reads the camera entities available to its
Home Assistant account. Cameras from the selected room appear first. Video loads only when the screen
is opened. The app keeps camera images in memory and marks the camera window as secure.

| View | TV remote controls |
| --- | --- |
| Live | Pick the starting camera and a single, two- or four-view layout. OK expands a feed and Back returns to the grid. Live previews are muted. |
| Events | Filter by camera, time range and object. Focus an event and press OK to play its clip or open the available picture. Use Up to open the snapshot or jump to live. |
| Recordings | Choose a camera, local date and hour. The coloured bar shows retained footage. Select a section to play, use the player controls to seek, then press Back to return. |

For **Live**, enable streaming for the relevant Home Assistant camera entities. The TV requests
Home Assistant HLS streams. In a grid it asks for lower bitrates when available. If the device
cannot decode a stream or the stream stalls, a labelled still refreshes about every six seconds
when snapshots are available. Try a smaller layout or Refresh to reopen streams.

For **Events** and **Recordings**, use the [Frigate integration for Home Assistant](https://github.com/blakeblackshear/frigate-hass-integration)
with its camera entities enabled. The TV reads the integration's camera and instance names and uses
its read-only WebSocket commands and authenticated media proxy. It needs no separate Frigate password.
If the history tabs are empty, verify that the same account can access that camera in Home Assistant,
the integration supports the history commands and Frigate still has footage. No extra public port is needed.

Events load in groups of up to 60 for one Frigate instance at a time. Choose a camera to change
instances. The object list includes common labels and those returned by the current search.
An event clip includes up to five seconds either side and is capped at five minutes. For longer
events, use Recordings. The timeline covers today and the 30 preceding dates in the TV's time zone.
Each playback request spans up to five minutes of retained footage. Gaps are left blank.
The TV cannot recover media that has expired or was never recorded.

### Advanced setup

For managed TVs, [scripts/setup-tv.sh](scripts/setup-tv.sh) documents optional ADB provisioning,
launcher overrides and permissions that some TVs omit from Settings. Review the changes before
running it. To update an existing installation over ADB, use
`scripts/update-tv.sh <tv-ip> [beta|stable|file.apk]`.

### Permissions, and what works without them

Nothing is required; each permission adds features. The admin page and the *Missing permissions*
diagnostic sensor in Home Assistant show what's off.

| Permission | Adds | Without it |
|---|---|---|
| Accessibility service | Home button capture, D-pad/OK/Back from HA, typing, live view, pop-ups without other permissions, voice button | Media and volume keys still work; pop-ups need *Display over other apps* |
| Display over other apps | Pop-ups and opening screens while another app is in front | Pop-ups only through the accessibility service |
| Usage access | Foreground app and idle timer without the accessibility service | Those come from the accessibility service only |
| Microphone | Wake words and push-to-talk | No voice |
| Install apps | Self-updates | Update with the script or by hand |

## Updates

The direct APK checks GitHub every six hours. Play builds leave updates to Google Play. Choose the channel on the admin page (Device → Updates):
**Stable** follows published releases, **Beta** follows every change. Home Assistant shows an
**App update** entity with an Install button, and the app can install updates by itself while the TV
isn't in use. Downloads are only installed if their SHA-256 matches the release and they're signed
with the same key as the installed app.

### Replacing the Google TV home screen

Open **Settings → Permissions** on the hub. Use Up and Down to move between options.
**Notification access** is for media sessions. **App notifications** controls the hub’s own
notifications. Neither is needed for Home button capture.

1. Try **Default home app**. Return to the hub and check the status. Press Home from another app.
2. If Home still takes you to Google TV, review the optional **Accessibility service** disclosure.
   Only enable **HA TV Hub home button and overlays** if you trust the installation and want
   the remote and screen access described there. If Android reports restricted settings, the
   app info menu may offer a separate approval. Some TVs omit this option.
3. Return to **Permissions** and confirm the service is connected. Choose **Home button → Off · Enable**.
   Try Home again. This setting is independent of Android’s launcher selection. Turn it off in the
   same place to undo capture. You can disable the service in Android Accessibility at any time.
4. If the device reserves Home or another service consumes the key, open HA TV Hub from Apps.
   The in-app Quick controls panel works without any extra permissions.

## Controlling the TV from Home Assistant

For MQTT, copy [`homeassistant/tv_hub_package.yaml`](homeassistant/tv_hub_package.yaml) into your packages
folder (or paste the scripts into the script editor). It adds:

- `script.tv_hub_notify`: pop-up with title, message, image and buttons
- `script.tv_hub_camera`: live camera picture-in-picture from go2rtc
- `script.tv_hub_command`: send any command below
- `script.tv_hub_launcher_config`: set a TV's home screen layout

Example: show the front door camera on the living room TV when someone is at the door:

```yaml
actions:
  - action: script.tv_hub_camera
    data:
      tv: living_room_tv
      stream: Front_door_low
      title: Front door
      duration: 60
```

### Multiple TVs

Start with the [two-room dashboard example](homeassistant/two-room-dashboard.yaml). Replace the example
entity IDs and ESPHome action names with those from your own devices. This gives you a shared view of
each screen, volume and controls. Layouts still belong to individual TVs.

### JSON commands

Publish to `tvhub/<tv>/cmd`:

| Action | Fields |
|---|---|
| `notify` | `title`, `message`, `duration` (s, 0 = until closed), `position` (`top_left` … `bottom_right`, `center`), `image` (URL or HA path), `actions` (`[{id, title, command?}]`), `tag`, `width` |
| `camera` | `stream` (go2rtc name) or `url` (rtsp/HLS), `title`, `duration`, `size` (`small`/`medium`/`large`/`full`), `position`, `audio` |
| `quick_controls` | Toggle the sidebar on a supported TV |
| `close_camera`, `close_notification`, `close_overlays` | – |
| `launch_app` | `package` or `app` (label) |
| `open_url` | `url` |
| `open_dashboard` | `path` (e.g. `/lovelace/living-room`) |
| `screensaver` | `state`: `on` / `off` |
| `volume` | `level` 0–100 |
| `home`, `back`, `reload` | – |
| `toast` | `message` |
| `launcher_config` | `config` (layout object, see below) |
| `refresh_apps` | Re-sends the app list to HA |
| `pair` | Opens the phone pairing screen (new token / MQTT login) |
| `key` | `key` (one key) or `keys` (list), see the ESPHome table above |
| `type_text` | `text`, `append` |
| `config` | Non-secret settings: `integration`, `device_name`, `screensaver_mode`, `screensaver_url`, `weather_entity`, `home_override`, `camera_url_template`, `launcher_config_url` |

A pop-up button can carry its own `command`, run on the TV when pressed, e.g. a "Show camera" button
that opens the camera without a round trip through HA.

### Camera streams

The camera overlay plays go2rtc's RTSP output by default: `rtsp://{ha_host}:8554/{stream}`. If go2rtc
runs inside the Frigate app, make sure port 8554 is exposed in the app's network settings. Change the
template in settings to use another host or an HLS URL.

## Admin page

Every TV serves its own admin page at `http://<tv-ip>:8124`. The ESPHome device page in Home
Assistant links to it (**Visit**), and the TV's IP is shown as the **Admin page** diagnostic sensor.
Sign in with a Home Assistant **administrator** account, on HA's own login page; there's no separate
password. Pair on the TV before using the admin page.

- **Now:** live view of the TV screen (Android 11+; DRM video shows black), a remote (D-pad, back,
  home, playback, volume, typing into search boxes; your keyboard's arrow keys work too), apps to
  open, quick actions and a health check.
- **Home screen:** edit tiles (with an entity picker), dashboards, favourite and hidden apps.
- **Screensaver:** clock, web page or HA dashboard, and the weather entity. Preview on the TV.
- **Pop-ups:** send a test notification or camera, and set the camera address template.
- **Device:** name, HA address, ESPHome/MQTT link, Home-button capture, admin port (0 turns the page
  off), MQTT broker, permissions, pairing code, and settings backup/restore between TVs.
- **Logs:** the app's recent log, with a filter.

Sessions last up to eight hours. Signing out or pairing again invalidates all admin sessions on
that TV. Pairing and administration use local HTTP. Only use them on a trusted network, keep their
ports private and set the admin port to 0 to disable the page.

## Home screen layout

The launcher is configured from Home Assistant, so every TV can be managed in one place. Send JSON
with `script.tv_hub_launcher_config`, publish it retained to `tvhub/<tv>/launcher/config`, or point
the app at a file (e.g. `/config/www/tvhub/living_room.json` served as `/local/tvhub/living_room.json`).

See [`homeassistant/launcher-config.example.json`](homeassistant/launcher-config.example.json):

- `tiles`: HA entities as cards. OK toggles lights/switches, runs scripts and scenes and presses buttons;
  **holding OK** opens a control panel: brightness, white temperature, colours and effects for lights;
  target temperature, modes and presets for climate; playback and volume for media players; covers; fans
- `dashboards`: HA dashboards opened full screen, signed in automatically with the token
- `pinned_apps` / `hidden_apps`: package names
- `weather_entity`: shown in the header and on the clock screensaver

### Power

The admin page remote has a Power button, and Home Assistant has a **Power** switch. While the TV is
asleep, the app keeps its connection (and Wi-Fi) awake so both still work; pressing an arrow, OK,
Back or Home on the admin remote also wakes the TV, like a real remote. Turn off **Stay connected
in standby** to let the box sleep fully (it then can't be woken from Home Assistant).

### Now playing on the screensaver

The screensaver shows a card with the album art, song and artist of what's playing: on the TV itself
(music apps and casting, with notification access), or else on any Home Assistant media player playing
music, such as Music Assistant players. You can pick which speakers to show on the admin page. Music
doesn't stop the screensaver from starting; video still does.

### Kiosk mode

Kiosk mode keeps the TV on one Home Assistant dashboard: Home, Back and other apps lead back to it.
To leave, hold Back for 3 seconds (or press Menu) and enter the PIN; the TV is then free for 10
minutes. Set it up on the admin page's Device tab, or with the **Kiosk mode** switch and **Kiosk page**
text in Home Assistant. Home Assistant can still open apps, pages and cameras.

Kiosk controls in Home Assistant: **Go to dashboard**, **Bring to front**, **Reload web view**,
**Restart app**, **Clear cache**, **Dismiss notifications**, **Show Music Assistant**, the **Current
page** sensor, and a **Screenshot** camera showing what's on the TV.

### Music Assistant

With Music Assistant in Home Assistant, the home screen gets Music rows (recently played albums,
playlists and radio) and a card that opens Music Assistant full screen. OK plays on the speaker set on
the admin page, or on this TV; hold OK to pick a speaker.

### The TV as a speaker (Sendspin)

New installations require pairing before playback by default. The admin page offers an explicit option to allow unpaired playback. Existing installations keep their setting.

The TV is a [Sendspin](https://www.sendspin-audio.com/) player, the protocol Music Assistant uses for
its own speakers. The TV finds Music Assistant (2.10.7 or newer) on the network and connects to it,
showing up as the TV's name, and Home
Assistant (2026.12 or newer) hands Music Assistant its pairing token over the encrypted ESPHome
connection, so the two pair with nothing to set up. Playback is synchronised with your other Sendspin
speakers, and the connection is encrypted (Noise KKpsk2).

When music starts the TV turns on (optional) and, if the home screen is showing, opens a now-playing
screen with the artwork, progress and controls. The song also shows on the home screen and the
screensaver. If another app starts playing, the TV steps out of the music. Settings, the pairing token
for pairing by hand, and an output delay for external speakers are on the admin page's Home screen tab.

### Rooms

Room cards are big photos with the room's name and a live summary (lights on and temperature, from its
Home Assistant area). OK opens the room's dashboard, or Home Assistant's page for the area. Add them on
the admin page's Home screen tab; photos can be Home Assistant paths such as `/local/rooms/kitchen.jpg`
(the `www` folder) or web addresses. The home screen uses the Outfit typeface (SIL Open Font License).

### Icons

Tiles and glance chips use the same icons as Home Assistant (Material Design Icons): an icon you set on
the tile (`mdi:sofa`, or an emoji), else the entity's icon from Home Assistant, else Home Assistant's
default for its domain, device class and state, such as a garage door open or closed, the battery
level or the weather. Lights that are on show their colour.

## Screensaver

Set it up on the admin page's **Screensaver** tab:

- **Modes:** clock (large, minimal or corner style), photo slideshow (crossfade and slow pan, a list
  of image addresses; `/local/...` and other HA paths are fetched with the TV's token), refreshing
  image (for example a camera snapshot), live go2rtc camera, web page, HA dashboard, or black.
- **On screen:** date, weather, the at-a-glance chips, and a corner clock over photos, cameras and
  pages. **Dim** darkens everything for night time.
- **When it starts:** after N idle minutes (any remote key counts as activity, and it waits while
  something is playing), from Home Assistant's screensaver switch, or from the TV's own timer as the
  system screensaver.

## Themes

New installations use **Dusk**, a mountain landscape drawn on the TV. The header puts the clock,
weather and media controls together. Medium app cards fit five across at the standard TV density.
Existing installations keep their theme. Choose Dusk on the admin page under **Home screen** to try it.
A custom wallpaper takes precedence over the landscape.

Other options include Classic, Glass (frosted cards over a blurred wallpaper),
Aurora, Minimal black or Seasonal (Christmas snow in December, Halloween in late October, Aurora the
rest of the year). Add a wallpaper image, an accent colour and a card size, choose which sections show
and in what order, and add at-a-glance chips. On the TV, hold OK on an app to favourite, move or hide
it; hidden apps come back from the **Hidden apps** card.

## Voice

The TV is an **Assist satellite** in Home Assistant, over the same ESPHome connection: it shows up with
an `assist_satellite` entity, a *Talk to Assist* button and a *Wake word* switch.

- **Wake words on the TV.** Okay Nabu, Hey Jarvis, Hey Mycroft or Alexa, detected on the TV with
  [microWakeWord](https://github.com/kahrendt/microWakeWord) models; nothing leaves the TV until it hears
  one. Needs a TV with a built-in far-field mic.
- **Two wake words, two assistants.** Like Voice PE, the TV listens for up to two wake words and each runs
  its own Assist pipeline (for example "Okay Nabu" → local assistant, "Hey Jarvis" → a cloud LLM).
  Choose them on the admin page's **Voice** tab (it shows each assistant's agent, speech-to-text, voice
  and language) or with the TV's *Wake word* / *Assistant* selects in HA. Push-to-talk uses assistant 1.
  *Finished speaking detection* and the TV's wake word sensitivity are on the same tab.
- **Custom wake words.** Put a microWakeWord v2 model (`.json` + `.tflite`) in HA's
  `config/custom_wake_words` folder and reload the TV's ESPHome integration: it appears in the wake word
  lists, and the TV downloads it (checked against HA's SHA-256) when you choose it.
- **Push-to-talk** requires a microphone Android makes available to the app. Use the Talk button on the admin page, the HA button entity, the
  `voice_talk` JSON action, or (optional) the remote's voice button when the accessibility service is on.
- Replies play on the TV and duck whatever is playing; follow-up questions are listened for
  automatically. `assist_satellite.announce` and `assist_satellite.start_conversation` speak on the TV.
- Choose Optional features in setup to grant microphone access (`RECORD_AUDIO`). If Google's own hands-free listening is on, it
  may compete for the mic: turn it off under Settings → Privacy → Google Assistant if the wake word
  doesn't respond.

Bundled wake word models are © their authors under Apache 2.0 (see `assets/wakeword/`); the audio
feature front end is TensorFlow's microfrontend (Apache 2.0) with KISS FFT (BSD).

## Building

```bash
./gradlew testReleaseUnitTest assembleRelease bundlePlay   # JDK 17, Android SDK 35, NDK + CMake 3.22.1
```

CI builds and tests every push. Pushes to `main` publish the **Beta** build (the rolling
[`dev` pre-release](../../releases/tag/dev)); to publish a **Stable** release, run the *Build APK* workflow
by hand with a version number (Actions → Build APK → Run workflow), then bump `VERSION` for the next
betas. Version codes come from the commit count, so every build sorts after the last.

Published builds are signed with the release key from the `TVHUB_KEYSTORE_BASE64`,
`TVHUB_KEYSTORE_PASSWORD`, `TVHUB_KEY_ALIAS` and `TVHUB_KEY_PASSWORD` secrets
(`scripts/create-release-key.command` makes the key on a Mac and adds them). Publishing fails if the key is missing. Pull requests use a public development key.
Use those artefacts only on test devices with test accounts. They may be incompatible with an installed
release. The Play bundle is built separately without the GitHub installer. CI checks the Play manifest
and installer class, plus 16 KB alignment of the APK's 64-bit native libraries. Upload to Play is manual.

## Notes and limits

- **Remote key presses:** Android doesn't let a normal app press arbitrary remote buttons. Use Home
  Assistant's *Android TV Remote* integration for D-pad/media keys; this app adds what that
  integration can't do (pop-ups, launcher, screensaver, opening URLs and dashboards).
- **Security:** the HA token and the ESPHome encryption key are stored in the app's private storage on
  the TV. The admin page needs a Home Assistant administrator to sign in. Use a dedicated MQTT user if
  you use MQTT.
- **Package name:** `uk.co.tsasystems.tvhub`.

## Roadmap

- Verify the [TV pilot](docs/tv-pilot.md) across brands and remotes.
- Validate native event history, recordings and camera grids on real Frigate installations.
- Validate Assist and Sendspin with different microphones and speakers.
- Add household profiles, schedules and parental controls within the hub.
- Extend the Home Assistant dashboard with shared layouts, per-TV overrides and rollback.
- Complete Play declarations, device testing, community documentation and release review.

## Licence

MIT
