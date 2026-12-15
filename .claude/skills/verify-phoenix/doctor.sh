#!/usr/bin/env bash
# Read-only readiness check for the verify-phoenix device harness.
# Usage: doctor.sh <agent-device-path> <hostId from device_open>
set -uo pipefail

ad="${1:-}"
pkg="com.devil.phoenixproject.debug"
root="$(git rev-parse --show-toplevel)"
apk="$root/androidApp/build/outputs/apk/debug/androidApp-debug.apk"

fail() { echo "FAIL $*"; exit 1; }

[ -n "$ad" ] && [ -x "$ad" ] || fail "agent-device path missing; call device_open and pass its command path"
[ "${2:-}" = local ] || fail "the APK hash check requires the local Android host from device_open"
[ -z "${ADB_SERVER_SOCKET:-}${ANDROID_ADB_SERVER_ADDRESS:-}${ANDROID_ADB_SERVER_PORT:-}" ] || fail "use the local default ADB server"
"$root/.claude/skills/verify-phoenix/build-apk.sh" --check || fail "APK or inputs changed, or no build receipt. Run .claude/skills/verify-phoenix/build-apk.sh"
echo "OK APK matches the build inputs at $(git -C "$root" rev-parse --short HEAD)"

serial=$("$ad" devices --json 2>/dev/null | jq -r '.data.devices | select(length == 1) | .[0] | select(.platform == "android") | .id')
[ -n "$serial" ] || fail "agent-device is not bound to exactly one Android device; call device_open again"

grep -qF "($pkg)" <<<"$("$ad" apps 2>&1)" || fail "$pkg not installed on $serial; run: $ad install $pkg $apk"
installed=$(adb -s "$serial" shell pm path "$pkg" | tr -d '\r' | sed -n 's/^package:\(.*base\.apk\)$/\1/p')
[ -n "$installed" ] || fail "no base.apk path for $pkg on $serial"
installed_sha=$(adb -s "$serial" shell sha256sum "$installed" | cut -d' ' -f1)
local_sha=$(sha256sum "$apk" | cut -d' ' -f1)
[ "$installed_sha" = "$local_sha" ] || fail "installed $pkg ($installed_sha) is not the local APK ($local_sha); run: $ad install $pkg $apk"
echo "OK $serial runs the local APK (sha256 ${local_sha:0:12})"

fg=$("$ad" appstate --json 2>/dev/null | jq -r '.data.package // empty')
[ "$fg" = "$pkg" ] || fail "foreground app is ${fg:-unknown}, not $pkg; run: $ad open $pkg"
echo "OK $pkg in foreground"

snap="$("$ad" snapshot 2>&1)" || fail "snapshot failed: $snap"
! grep -q "End User License Agreement" <<<"$snap" || fail "first-run EULA is showing; accept it (features/launch-splash.md, First run)"
echo "OK past the first-run EULA"
