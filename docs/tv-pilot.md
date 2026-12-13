# HA TV Hub household pilot

Use a spare Android TV or Google TV device and a test Home Assistant account. Record the app version,
TV model, Android version, remote, video app and whether any advanced permission was enabled. Keep
tokens, QR codes, camera images, audio, personal addresses and raw configuration out of bug reports.

## Build and installation

- [ ] For a household pilot, use an APK signed with the release key. The development APK and AAB built
  on pull requests use a public test key. Use them only in an isolated test setup. Never uninstall
  an existing household installation just to try a different signing key.
- [ ] On an eligible TV, transfer the APK by phone with developer options off. Record download and
  installation time separately. Deny every optional permission. Check Back exits ordinary app mode.
- [ ] First try Use apps only with Home Assistant offline. Open a local app and return to the hub.
- [ ] Reopen setup. Check local discovery with a single server, multiple servers and multicast
  disabled. Ensure manual entry always works and suggestions never start sign-in automatically.
- [ ] Scan the QR code, decline the server once and retry. Check a cancelled or expired
  attempt leaves any previous connection intact. Test an incorrect address and a Wi-Fi interruption.
- [ ] Accept the correct address, sign in on the phone and select Finish without remote control.
  Choose a room. Operate a lamp, open a dashboard and preview a camera. Aim for four of five households
  to operate their first light within five minutes from first open without help.
- [ ] Repeat on an existing signed installation with the same key. Check device ID, favourites,
  account, integration, existing Home preference and custom sections survive an upgrade.
- [ ] Re-pair to another test server. Confirm the previous admin session is rejected and the old
  dashboard cannot reopen with its old credentials. Confirm a non-admin cannot use the admin page.

## Chromecast with Google TV, Android TV OS 14

- [ ] Check the room name, greeting, weather and time. Confirm the launcher has no logo or fixed app title.
- [ ] Open Settings → Permissions. From the first row use only Down to reach Notification access,
  App notifications, Turn the TV on and Done. Open each notification option and verify focus on return.
- [ ] Choose Default home app if offered. Record where the physical Home key goes from a video app.
  Separately, with a trusted test build, opt into Accessibility, then enable Home button capture.
  Repeat with Quick controls open. Disable capture and verify the stock behaviour returns.
- [ ] Look for Display over other apps and test pop-ups with each supported permission individually.
  Record any unavailable system menu or restricted setting. Keep the stock launcher installed.
- [ ] Check the wake settings shortcut and fallback guidance. With standby networking and HDMI-CEC,
  sleep the TV and try Power from Home Assistant. Record box wake and display wake separately.
- [ ] Hold OK on an album, wait, then release. Verify no playback starts until a new selection.
  Choose a second speaker. Repeat with Back to cancel and with a short press for the default speaker.
- [ ] Open a dashboard from Home Assistant while Quick controls is open. With the dashboard kiosk
  preference on, verify both sidebars disappear and no empty strip remains after a page change.
  Disable the preference and reopen the dashboard to confirm normal Home Assistant navigation.

## Remote and playback

- [ ] Check focus at 720p, 1080p and 4K. Hold OK to edit an app, move it and return to the same row.
  Let the music row load. Check it leaves the current selection in place.
- [ ] Check the sidebar in the launcher first. Change brightness on the phone and watch the panel
  update. Restart Home Assistant and check the controls recover without a new sign-in.
- [ ] Enable the optional overlay or accessibility route. Pick a compatible remote key if available.
  Play a film, open Quick controls, dim the lights and check the muted camera. Close with Back.
  Record any audio interruption, playback pause or unexpected key reaching the player.
- [ ] Trigger a doorbell pop-up while the panel is visible. Clear both overlays. Retry on protected
  content and record blocked apps. Disable the permission and confirm in-app controls still work.
- [ ] With ESPHome enabled, add both TVs in Home Assistant. Try the two-room dashboard. Verify
  each button affects only its room, then disconnect one TV and repeat on the other.

## Launcher and Frigate

- [ ] Confirm a clean installation uses Dusk and an upgraded TV keeps the saved theme. Try a custom
  wallpaper, a long room name and a weather entity. Disable dashboards and confirm Settings stays reachable.
- [ ] Compare a normal Home Assistant camera and a renamed Frigate camera. Both should appear in Live.
  Only Frigate cameras with instance metadata should be offered for history.
- [ ] On a limited device, try one, two and four live streams. Check whether low-bitrate options exist.
  Expand one view, press Back, then interrupt the stream. Confirm fallback stills are clearly labelled.
  Check the TV releases players when you leave and other apps can still play video.
- [ ] Compare a known front-door event against Frigate, including time zone and object label. Filter
  by camera and type. Open a snapshot, play a clip, seek, switch to live and return to the same event.
  Repeat with an image-only event and one whose clip has expired. Try a second Frigate instance if available.
- [ ] Select an hour with gaps. Compare the marked windows against retained recordings. Test playback,
  seeking, earlier and later hours, a midnight boundary and a daylight-saving transition if available.
- [ ] Check a restricted account. Verify which feeds and history the integration actually permits
  before allowing household access. Do not treat the current launcher as a parental control.

### Optional emulator check for contributors

Include [tv-smoke] in a pull request description before pushing to run the disposable Android
emulator check after the build. The runner uses a landscape Android 13 image, a local HA protocol
fixture and generated test patterns. The test injects fixture settings over ADB and simulates D-pad
input. Never run this script against a household TV. It exercises interface navigation and media
requests. Verify actual picture quality, audio and permissions separately on a physical device.

## Voice and music

- [ ] Enable microphone access with ESPHome paired. Try push-to-talk, then wake words from near
  and far with a film playing. Record misses, false activations, reply destination and volume recovery.
- [ ] Unplug and reconnect a test USB microphone. Check recovery after an input error. Revoke
  microphone access and verify capture stays off. Confirm voice still works after reopening the app.
- [ ] Pair Music Assistant, test grouped playback and check for drift over 30 minutes. Restart
  Music Assistant, toggle Sendspin twice and resume. Check for duplicate playback or stale artwork.

## Before distribution

- [ ] Verify the existing release signing identity, Play signing strategy and version codes.
  Install and update through internal testing. Verify that only the direct APK offers GitHub updates.
- [ ] Review foreground service and accessibility disclosures, privacy policy and data safety
  declarations. Check TV listing art, banner, screenshots, remote navigation and compatibility.
- [ ] Record Pass, Fail or Blocked for each test, include steps to reproduce and ask whether the
  household still uses the hub a week later. Publish only verified device and feature combinations.
