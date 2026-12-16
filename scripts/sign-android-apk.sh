#!/usr/bin/env bash
set -euo pipefail
if [[ $# != 2 && $# != 4 ]]; then
  echo 'Usage: sign-android-apk.sh unsigned.apk signed.apk [unsigned.aab signed.aab]' >&2
  exit 2
fi
unsigned=${1:?Specify the unsigned APK}
signed=${2:?Specify the signed APK output}
tools=${ANDROID_BUILD_TOOLS:?Set ANDROID_BUILD_TOOLS to the Android SDK build-tools directory}

for name in ANDROID_KEYSTORE_BASE64 ANDROID_KEYSTORE_PASSWORD ANDROID_KEY_ALIAS ANDROID_KEY_PASSWORD; do
  if [[ -z "${!name:-}" ]]; then
    printf '::error::Missing %s in the release GitHub environment. See docs/releasing.md.\n' "$name"
    exit 1
  fi
done

umask 077
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
printf '%s' "$ANDROID_KEYSTORE_BASE64" | base64 --decode > "$scratch/release.keystore"
unset ANDROID_KEYSTORE_BASE64
"$tools/zipalign" -f -P 16 4 "$unsigned" "$scratch/aligned.apk"
"$tools/apksigner" sign \
  --ks "$scratch/release.keystore" --ks-key-alias "$ANDROID_KEY_ALIAS" \
  --ks-pass env:ANDROID_KEYSTORE_PASSWORD --key-pass env:ANDROID_KEY_PASSWORD \
  --out "$scratch/signed.apk" "$scratch/aligned.apk"
"$tools/zipalign" -c -P 16 4 "$scratch/signed.apk"
expected=$(keytool -exportcert -keystore "$scratch/release.keystore" \
  -storepass:env ANDROID_KEYSTORE_PASSWORD -alias "$ANDROID_KEY_ALIAS" |
  sha256sum | cut -d ' ' -f 1)
actual=$("$tools/apksigner" verify --print-certs "$scratch/signed.apk" |
  awk -F ': ' '/^Signer #[0-9]+ certificate SHA-256 digest:/ {gsub(/:/, "", $2); print tolower($2)}')
if [[ ! "$actual" =~ ^[0-9a-f]{64}$ || "$actual" != "$expected" ]]; then
  echo '::error::The verified APK signer does not match the expected signing certificate.'
  exit 1
fi
if [[ $# == 4 ]]; then
  if [[ "$(dirname "$signed")" == "$(dirname "$4")" ]]; then
    echo 'APK and Play bundle need separate artifact directories.' >&2
    exit 2
  fi
  jarsigner -keystore "$scratch/release.keystore" \
    -storepass:env ANDROID_KEYSTORE_PASSWORD -keypass:env ANDROID_KEY_PASSWORD \
    -signedjar "$scratch/signed.aab" "$3" "$ANDROID_KEY_ALIAS"
  jarsigner -verify -strict -keystore "$scratch/release.keystore" \
    -storepass:env ANDROID_KEYSTORE_PASSWORD "$scratch/signed.aab" "$ANDROID_KEY_ALIAS"
  mkdir -p "$(dirname "$4")"
  mv "$scratch/signed.aab" "$4"
  (cd "$(dirname "$4")" && sha256sum "$(basename "$4")" > SHA256SUMS.txt)
fi
mkdir -p "$(dirname "$signed")"
mv "$scratch/signed.apk" "$signed"
(cd "$(dirname "$signed")" && sha256sum "$(basename "$signed")" > SHA256SUMS.txt)
printf 'Verified APK signing certificate SHA-256 %s\n' "$actual"
