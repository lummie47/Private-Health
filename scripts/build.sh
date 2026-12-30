#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
bash ./gradlew :phone:assembleDirectRelease :watch:assembleDirectRelease "$@"
bash scripts/audit.sh
