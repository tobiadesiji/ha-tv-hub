#!/usr/bin/env bash
# Installs or updates HA TV Hub on a TV over ADB, keeping its settings.
#
#   scripts/update-tv.sh <tv-ip[:port]> [beta|stable|path/to.apk]
#
# If the TV has a build signed with a different key (for example a dev build before
# the release key existed), Android can't update it in place. This script then backs up
# the app's settings (Home Assistant identity, encryption key, sign-in, home screen),
# reinstalls, and restores them, so Home Assistant keeps seeing the same device.
set -euo pipefail

TV="${1:?Usage: $0 <tv-ip[:port]> [beta|stable|file.apk]}"
[[ "$TV" == *:* ]] || TV="$TV:5555"
SOURCE="${2:-beta}"
PKG="uk.co.tsasystems.tvhub"
REPO="tobiadesiji/ha-tv-hub"
ADB="$(command -v adb || echo /opt/homebrew/bin/adb)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

say() { printf '\n==> %s\n' "$*"; }
ash() { "$ADB" -s "$TV" shell "$@"; }

say "Connecting to $TV"
"$ADB" connect "$TV" >/dev/null || true
"$ADB" -s "$TV" get-state 2>/dev/null | grep -q device || { echo "Can't reach the TV at $TV. Is network debugging on?"; exit 1; }

case "$SOURCE" in
  beta)   URL="https://github.com/$REPO/releases/download/dev/ha-tv-hub-dev.apk" ;;
  stable) URL="$(curl -fsSL "https://api.github.com/repos/$REPO/releases/latest" | grep -o '"browser_download_url": *"[^"]*\.apk"' | head -1 | cut -d'"' -f4)" ;;
  *)      URL="" ;;
esac
APK="$WORK/ha-tv-hub.apk"
if [[ -n "$URL" ]]; then
  say "Downloading the $SOURCE build"
  curl -fL -o "$APK" "$URL"
else
  cp "$SOURCE" "$APK"
fi

grant() {
  say "Granting permissions"
  ash appops set "$PKG" SYSTEM_ALERT_WINDOW allow || true
  ash appops set "$PKG" GET_USAGE_STATS allow || true
  ash appops set "$PKG" REQUEST_INSTALL_PACKAGES allow || true
  ash appops set "$PKG" TURN_SCREEN_ON allow 2>/dev/null || true
  ash pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
  ash pm grant "$PKG" android.permission.RECORD_AUDIO 2>/dev/null || true
  ash cmd notification allow_listener "$PKG/$PKG.media.MediaListener" 2>/dev/null || true
  ash dumpsys deviceidle whitelist "+$PKG" >/dev/null || true
  local svc="$PKG/$PKG.access.HubAccessibilityService" cur new
  cur="$(ash settings get secure enabled_accessibility_services | tr -d '\r')"
  if [[ "$cur" != *"$svc"* ]]; then
    if [[ -z "$cur" || "$cur" == "null" ]]; then new="$svc"; else new="$cur:$svc"; fi
    ash "settings put secure enabled_accessibility_services '$new'"
  fi
  ash settings put secure accessibility_enabled 1 || true
}

say "Installing"
set +e
out="$("$ADB" -s "$TV" install -r -g "$APK" 2>&1)"
set -e
echo "$out"

if grep -q "INSTALL_FAILED_UPDATE_INCOMPATIBLE" <<<"$out"; then
  say "This build is signed with a different key: moving your settings across"
  DATA="/sdcard/Android/data/$PKG/files"
  res="$(ash am broadcast -n "$PKG/.service.ProvisionReceiver" -a "$PKG.BACKUP" | tr -d '\r')"
  if ! grep -q "result=1" <<<"$res" || ! "$ADB" -s "$TV" pull "$DATA/migration.json" "$WORK/migration.json" >/dev/null; then
    echo "The installed version is too old to back up its settings."
    echo "Continuing will reinstall it fresh: you'd pair it with Home Assistant again and it would"
    echo "appear as a new device. Press Enter to continue, or Ctrl+C to stop."
    read -r _
  fi
  "$ADB" -s "$TV" uninstall "$PKG"
  "$ADB" -s "$TV" install -g "$APK"
  if [[ -f "$WORK/migration.json" ]]; then
    ash mkdir -p "$DATA"
    "$ADB" -s "$TV" push "$WORK/migration.json" "$DATA/migration.json" >/dev/null
    res="$(ash am broadcast -n "$PKG/.service.ProvisionReceiver" -a "$PKG.RESTORE" | tr -d '\r')"
    grep -q "result=1" <<<"$res" && echo "Settings restored." || echo "Couldn't restore the settings (see above)."
    ash rm -f "$DATA/migration.json" || true
  fi
  grant
  ash settings put secure screensaver_components "$PKG/.screensaver.HubDreamService" || true
  ash cmd package set-home-activity "$PKG/.launcher.LauncherActivity" >/dev/null 2>&1 || true
elif grep -q "^Success" <<<"$out"; then
  grant
else
  echo "Install failed."
  exit 1
fi

# No need to open the app: it restarts its background service by itself after an update,
# and opening it would interrupt whatever is on the TV.
say "Done: $(ash dumpsys package "$PKG" | grep -m1 versionName | tr -d ' \r')"
