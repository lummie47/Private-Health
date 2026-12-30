#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
tools="$ANDROID_HOME/build-tools/35.0.0"
for role in phone watch; do
    apk="$role/build/outputs/apk/direct/release/$role-direct-release-unsigned.apk"
    manifests="$role/build/intermediates/merged_manifests/directRelease"
    test -s "$apk"
    mapfile -d '' -t files < <(find "$manifests" -name AndroidManifest.xml -print0)
    (( ${#files[@]} > 0 ))
    for target in "${files[@]}" "$apk"; do
        python3 -B scripts/check-radio.py --aapt "$tools/aapt" --direct-release "$role" "$target"
    done
    python3 -I -B scripts/check-personal-ui.py "$apk"
    "$tools/zipalign" -c -P 16 4 "$apk"
    echo "$role release verified"
done
