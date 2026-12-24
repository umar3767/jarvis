#!/usr/bin/env bash
# Run from the signed APK directory with an independent public recipient certificate.
set -euo pipefail
umask 077
: "${GITHUB_SHA:?Source commit required}"
[[ "$GITHUB_SHA" =~ ^[0-9a-f]{40}$ ]]
recipient="${1:?Recipient certificate required}"
outputs="${2:?Gradle outputs directory required}"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
printf '%s\n' "$GITHUB_SHA" >"$work/revision"
sha256sum JARVIS-{Full,Lite}-{ARM64,Universal}.apk >"$work/apks"
for f in full lite; do
  cp "$outputs/mapping/${f}Release/mapping.txt" "$work/$f.map"
  symbols="$outputs/native-debug-symbols/${f}Release/native-debug-symbols.zip"
  if [[ -s "$symbols" ]]; then cp "$symbols" "$work/$f-symbols.zip"; fi
  unzip -q "JARVIS-${f^}-Universal.apk" 'lib/*/*.so' -d "$work/$f"
  (
    cd "$work"
    for so in "$f"/lib/*/*.so; do
      sha256sum "$so"
      readelf -n "$so" | awk '/Build ID:/ { print }'
    done >"$f-libraries"
  )
  rm -r "$work/$f"
done
tar -czf - -C "$work" . | openssl cms -encrypt -binary -aes-256-gcm -outform DER -out diagnostics.cms "$recipient"
