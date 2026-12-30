#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
python3 -I -B scripts/check-personal-ui.py --self-test
bash ./gradlew :core:model:test :core:protocol:test :core:analytics:test \
    :checks:local-link:test :checks:local-link:radioQueueTest \
    :phone:lintDirectRelease :watch:lintDirectRelease "$@"
