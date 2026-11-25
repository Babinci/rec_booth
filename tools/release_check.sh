#!/usr/bin/env bash
# Release gate for one APK: expected signer (optional), aligned, right package/version, no INTERNET permission.
#   EXPECTED_SIGNER=<sha256 of your cert> tools/release_check.sh app-release.apk 7 1.6
set -euo pipefail
apk="$1"; want_code="$2"; want_name="$3"
here="$(cd "$(dirname "$0")" && pwd)"
. "$here/env.sh"
bt="$ANDROID_HOME/build-tools/34.0.0"
expected="${EXPECTED_SIGNER:-}"
certs="$("$bt/apksigner" verify --verbose --print-certs "$apk")"
echo "$certs" | grep -E "Verified using v[0-9] scheme.*true|Number of signers"
signer="$(echo "$certs" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')"
if [ -n "$expected" ]; then [ "$signer" = "$expected" ] || { echo "FAIL signer $signer"; exit 1; }; fi
echo "signer  $signer"
"$bt/zipalign" -c 4 "$apk" && echo "zipalign -c 4: ok"
badge="$("$bt/aapt" dump badging "$apk")"
echo "$badge" | head -1
echo "$badge" | head -1 | grep -q "name='app.booth' versionCode='$want_code' versionName='$want_name'" || { echo "FAIL badging"; exit 1; }
perms="$(echo "$badge" | grep "^uses-permission" | sed "s/uses-permission: name=//")"
echo "permissions: $(echo $perms | tr -d "'")"
if echo "$perms" | grep -q "android.permission.INTERNET"; then echo "FAIL: INTERNET permission"; exit 1; fi
echo "sha256  $(sha256sum "$apk" | cut -d' ' -f1)  $(stat -c %s "$apk") bytes"
echo "RELEASE CHECK OK"
