#!/usr/bin/env bash
# Installs and configures HA TV Hub on an Android TV / Google TV over ADB.
#
# Usage:
#   scripts/setup-tv.sh <tv-ip[:port]> [path/to/app.apk] [--disable-stock-launcher | --restore-stock-launcher]
#
# Settings come from environment variables (any you leave unset are not changed):
#   TVHUB_HA_URL           http://192.168.1.128:8123
#   TVHUB_HA_TOKEN         long-lived access token
#   TVHUB_MQTT_HOST        broker host (blank = same host as HA)
#   TVHUB_MQTT_PORT        1883
#   TVHUB_MQTT_USER / TVHUB_MQTT_PASS
#   TVHUB_DEVICE_NAME      "Living Room TV"
#   TVHUB_NODE_ID          living_room_tv   (MQTT topic id; keep it stable)
#   TVHUB_WEATHER_ENTITY   weather.home
#   TVHUB_SCREENSAVER_MODE clock | url | dashboard
#   TVHUB_SCREENSAVER_URL  https://... or /lovelace/xmas
#   TVHUB_CAMERA_URL_TEMPLATE rtsp://{ha_host}:8554/{stream}
#   TVHUB_LAUNCHER_CONFIG_URL /local/tvhub/living_room.json
#
# Before running: on the TV enable Developer options (Settings > System > About > tap "Android TV OS build"
# 7 times), then turn on USB debugging / Wireless debugging. Accept the "Allow debugging?" prompt on the TV.
set -euo pipefail

PKG="uk.co.tsasystems.tvhub"
TV="${1:?Usage: $0 <tv-ip[:port]> [apk] [--disable-stock-launcher|--restore-stock-launcher]}"
shift
APK=""
LAUNCHER_MODE=""
for arg in "$@"; do
  case "$arg" in
    --disable-stock-launcher) LAUNCHER_MODE="disable" ;;
    --restore-stock-launcher) LAUNCHER_MODE="restore" ;;
    *) APK="$arg" ;;
  esac
done

[[ "$TV" == *:* ]] || TV="$TV:5555"

say() { printf '\n\033[1;36m==> %s\033[0m\n' "$*"; }
ash() { adb -s "$TV" shell "$@"; }
# Run a command on the TV with each argument safely quoted.
ash_quoted() { adb -s "$TV" shell "$(printf '%q ' "$@")"; }

say "Connecting to $TV"
adb connect "$TV" >/dev/null
adb -s "$TV" wait-for-device
echo "Model: $(ash getprop ro.product.model | tr -d '\r')  Android $(ash getprop ro.build.version.release | tr -d '\r')"

if [[ -n "$APK" ]]; then
  say "Installing $APK"
  adb -s "$TV" install -r -g "$APK"
fi

ash pm path "$PKG" >/dev/null || { echo "HA TV Hub is not installed. Pass the APK path."; exit 1; }

say "Granting permissions"
ash appops set "$PKG" SYSTEM_ALERT_WINDOW allow || true
ash appops set "$PKG" GET_USAGE_STATS allow || true
ash appops set "$PKG" REQUEST_INSTALL_PACKAGES allow || true
ash appops set "$PKG" TURN_SCREEN_ON allow 2>/dev/null || true
ash pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
ash pm grant "$PKG" android.permission.RECORD_AUDIO 2>/dev/null || true
ash cmd notification allow_listener "$PKG/$PKG.media.MediaListener" 2>/dev/null || true
# Keep the bridge alive: exempt from battery optimisation / app standby.
ash dumpsys deviceidle whitelist "+$PKG" >/dev/null || true

say "Enabling the accessibility service (Home button, foreground app, overlays)"
SVC="$PKG/$PKG.access.HubAccessibilityService"
CUR="$(ash settings get secure enabled_accessibility_services | tr -d '\r')"
if [[ "$CUR" != *"$SVC"* ]]; then
  if [[ -z "$CUR" || "$CUR" == "null" ]]; then NEW="$SVC"; else NEW="$CUR:$SVC"; fi
  ash_quoted settings put secure enabled_accessibility_services "$NEW"
fi
ash settings put secure accessibility_enabled 1

say "Setting the screensaver"
ash settings put secure screensaver_components "$PKG/.screensaver.HubDreamService" || true
ash settings put secure screensaver_enabled 1 || true

say "Setting HA TV Hub as the home app"
ash cmd package set-home-activity "$PKG/.launcher.LauncherActivity" || echo "(set-home-activity not supported here; the accessibility service still catches Home)"

case "$LAUNCHER_MODE" in
  disable)
    say "Disabling the stock Google TV / Android TV launcher"
    echo "To undo: $0 $TV --restore-stock-launcher"
    for p in com.google.android.apps.tv.launcherx com.google.android.tungsten.setupwraith com.google.android.tvlauncher; do
      ash pm disable-user --user 0 "$p" 2>/dev/null && echo "disabled $p" || true
    done
    ;;
  restore)
    say "Re-enabling the stock launcher"
    for p in com.google.android.apps.tv.launcherx com.google.android.tungsten.setupwraith com.google.android.tvlauncher; do
      ash pm enable "$p" 2>/dev/null && echo "enabled $p" || true
    done
    ;;
esac

say "Sending settings"
ARGS=()
add() { local key="$1" val="${2:-}"; [[ -n "$val" ]] && ARGS+=(--es "$key" "$val"); return 0; }
add ha_url "${TVHUB_HA_URL:-}"
add ha_token "${TVHUB_HA_TOKEN:-}"
add mqtt_host "${TVHUB_MQTT_HOST:-}"
add mqtt_port "${TVHUB_MQTT_PORT:-}"
add mqtt_user "${TVHUB_MQTT_USER:-}"
add mqtt_pass "${TVHUB_MQTT_PASS:-}"
add device_name "${TVHUB_DEVICE_NAME:-}"
add node_id "${TVHUB_NODE_ID:-}"
add weather_entity "${TVHUB_WEATHER_ENTITY:-}"
add screensaver_mode "${TVHUB_SCREENSAVER_MODE:-}"
add screensaver_url "${TVHUB_SCREENSAVER_URL:-}"
add camera_url_template "${TVHUB_CAMERA_URL_TEMPLATE:-}"
add launcher_config_url "${TVHUB_LAUNCHER_CONFIG_URL:-}"
if (( ${#ARGS[@]} )); then
  ash_quoted am broadcast -n "$PKG/.service.ProvisionReceiver" -a "$PKG.PROVISION" "${ARGS[@]}"
else
  echo "(no TVHUB_* variables set - skipping)"
fi

say "Starting HA TV Hub"
ash am start -n "$PKG/.launcher.LauncherActivity" >/dev/null

say "Done"
echo "Check Home Assistant > Settings > Devices & services > MQTT for the new TV device."
