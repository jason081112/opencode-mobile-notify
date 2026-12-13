#!/usr/bin/env bash
# Creates a stable signing keystore with keytool and persists it back into the
# repository's Variables, so every future build signs with the same key.
#
# Run locally (needs java/keytool), or let the workflow call it on the first run.
#
#   SIGNING_TOKEN=ghp_... bash scripts/bootstrap-signing.sh
#
# The token needs `actions:write` (variables API) on this repository.
set -euo pipefail

REPO="${REPO:-jason081112/opencode-mobile-notify}"
ALIAS="${ALIAS:-opencode-notify}"
PASSWORD="${PASSWORD:-opencode-notify}"
KEYSTORE="${KEYSTORE:-release.keystore}"

command -v keytool >/dev/null 2>&1 || { echo "keytool not found (install a JDK)" >&2; exit 1; }

if [ -f "$KEYSTORE" ]; then
  echo "Keystore already exists: $KEYSTORE (delete it to regenerate)"
else
  keytool -genkeypair \
    -keystore "$KEYSTORE" \
    -storetype PKCS12 \
    -alias "$ALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -validity 36500 \
    -storepass "$PASSWORD" \
    -keypass "$PASSWORD" \
    -dname "CN=OpenCode Notify, OU=Mobile, O=OpenCode, C=CN"
  echo "Generated $KEYSTORE"
fi

B64="$(base64 < "$KEYSTORE" | tr -d '\n')"

set_var() {
  local name="$1" value="$2"
  gh api -X POST "repos/$REPO/actions/variables" \
    -f name="$name" -f value="$value" >/dev/null 2>&1 \
  || gh api -X PATCH "repos/$REPO/actions/variables/$name" \
       -f name="$name" -f value="$value" >/dev/null
  echo "  $name written"
}

echo "Writing variables to $REPO"
set_var SIGNING_KEYSTORE_B64 "$B64"
set_var SIGNING_STORE_PASSWORD "$PASSWORD"
set_var SIGNING_KEY_ALIAS "$ALIAS"
set_var SIGNING_KEY_PASSWORD "$PASSWORD"

echo "Done. Future CI runs will sign release APKs with this key:"
keytool -list -v -keystore "$KEYSTORE" -storepass "$PASSWORD" | grep -E "SHA256|Alias name"
