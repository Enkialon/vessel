#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$root"

serial="${1:-9d535117}"
adb="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}/platform-tools/adb"
pkg=dev.vhyng.virtualengine
component="${pkg}/${pkg}.SpaceHomeActivity"

if [[ ! -x "$adb" ]]; then
  echo "找不到 adb: $adb" >&2
  exit 1
fi

"$adb" -s "$serial" wait-for-device
./gradlew :app:assembleDebug
"$adb" -s "$serial" install -r "$root/app/build/outputs/apk/debug/app-debug.apk"
"$adb" -s "$serial" shell "am start -n '${component}'"
