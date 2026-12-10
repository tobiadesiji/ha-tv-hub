#!/bin/bash
# Creates HA TV Hub's release signing key on this Mac and stores it in GitHub so the
# release workflow can sign public builds. Double-click to run. Run it ONCE: every public
# release must be signed with the same key, forever. Keep the backup it makes somewhere safe.
set -euo pipefail
REPO="tobiadesiji/ha-tv-hub"
ALIAS="ha-tv-hub-release"
DIR="$HOME/Documents/HA TV Hub signing key"
KS="$DIR/ha-tv-hub-release.p12"

echo "HA TV Hub - create release signing key"
echo
if [ -e "$KS" ]; then
  echo "A key already exists at:"
  echo "  $KS"
  echo "Nothing was changed. (Delete it only if you have never published a release with it.)"
  read -r -p "Press Enter to close" _; exit 0
fi
mkdir -p "$DIR"; chmod 700 "$DIR"

PASS=$(openssl rand -base64 48 | tr -dc 'A-Za-z0-9' | cut -c1-32)
DNAME="CN=HA TV Hub, O=TSA Systems, C=GB"

KEYTOOL=""
for k in "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/keytool" \
         "$(/usr/libexec/java_home 2>/dev/null)/bin/keytool" "$(command -v keytool || true)"; do
  if [ -n "$k" ] && [ -x "$k" ] && "$k" -help >/dev/null 2>&1; then KEYTOOL="$k"; break; fi
done

if [ -n "$KEYTOOL" ]; then
  echo "Creating the key with keytool..."
  "$KEYTOOL" -genkeypair -keystore "$KS" -storetype PKCS12 -storepass "$PASS" -keypass "$PASS" \
    -alias "$ALIAS" -keyalg RSA -keysize 4096 -validity 10950 -dname "$DNAME" >/dev/null
else
  echo "Creating the key with openssl..."
  TMP=$(mktemp -d)
  openssl req -x509 -newkey rsa:4096 -sha256 -days 10950 -nodes \
    -subj "/CN=HA TV Hub/O=TSA Systems/C=GB" -keyout "$TMP/key.pem" -out "$TMP/cert.pem" 2>/dev/null
  openssl pkcs12 -export -name "$ALIAS" -inkey "$TMP/key.pem" -in "$TMP/cert.pem" \
    -keypbe PBE-SHA1-3DES -certpbe PBE-SHA1-3DES -macalg sha1 \
    -out "$KS" -passout "pass:$PASS"
  rm -rf "$TMP"
fi
chmod 600 "$KS"

cat > "$DIR/README.txt" <<TXT
HA TV Hub release signing key - created $(date)

ha-tv-hub-release.p12   the key (PKCS12)
alias                   $ALIAS
password                $PASS   (store and key use the same password)

Keep a copy of this folder in your password manager or another safe place.
If the key is lost, existing users can't receive updates and would have to reinstall.
Never commit this file or share it.

GitHub secrets used by the release workflow (repo $REPO):
  TVHUB_KEYSTORE_BASE64   base64 of ha-tv-hub-release.p12
  TVHUB_KEYSTORE_PASSWORD the password above
  TVHUB_KEY_ALIAS         $ALIAS
  TVHUB_KEY_PASSWORD      the password above
TXT
chmod 600 "$DIR/README.txt"
echo "Key and backup notes saved in: $DIR"
echo

GH=$(command -v gh || ls /opt/homebrew/bin/gh /usr/local/bin/gh 2>/dev/null | head -1 || true)
if [ -n "$GH" ] && "$GH" auth status >/dev/null 2>&1; then
  echo "Adding the secrets to GitHub ($REPO)..."
  base64 -i "$KS" | "$GH" secret set TVHUB_KEYSTORE_BASE64 -R "$REPO"
  printf '%s' "$PASS" | "$GH" secret set TVHUB_KEYSTORE_PASSWORD -R "$REPO"
  printf '%s' "$ALIAS" | "$GH" secret set TVHUB_KEY_ALIAS -R "$REPO"
  printf '%s' "$PASS" | "$GH" secret set TVHUB_KEY_PASSWORD -R "$REPO"
  echo "Done. GitHub now has the 4 secrets."
else
  base64 -i "$KS" > "$DIR/keystore-base64.txt"; chmod 600 "$DIR/keystore-base64.txt"
  echo "The GitHub CLI isn't set up here, so add the 4 secrets by hand:"
  echo "  1. Open https://github.com/$REPO/settings/secrets/actions"
  echo "  2. New repository secret for each line in README.txt in the folder above"
  echo "     (TVHUB_KEYSTORE_BASE64 is the contents of keystore-base64.txt)."
  echo "  3. Then delete keystore-base64.txt."
  open "https://github.com/$REPO/settings/secrets/actions" 2>/dev/null || true
  open "$DIR" 2>/dev/null || true
fi
echo
echo "Tell Claude it's done (no need to share the key or password)."
read -r -p "Press Enter to close" _
