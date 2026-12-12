#!/usr/bin/env bash
# Read-only readiness check for the verify-phoenix device harness.
# Usage: doctor.sh <agent-device-path>
set -uo pipefail

ad="${1:-}"
pkg="com.devil.phoenixproject.debug"
root="$(git rev-parse --show-toplevel)"
apk="$root/androidApp/build/outputs/apk/debug/androidApp-debug.apk"
inputs=(shared androidApp third_party gradle '*.gradle.kts')

fail() { echo "FAIL $*"; exit 1; }

[ -n "$ad" ] && [ -x "$ad" ] || fail "agent-device path missing; call device_open and pass its command path"
[ -f "$apk" ] || fail "no debug APK at $apk; run ./gradlew -Pskip.supabase.check=true :androidApp:assembleDebug"

# Checkouts and edits bump file mtimes, so an APK older than any build input was built from other code.
apk_time=$(stat -c %Y "$apk")
newest=$(cd "$root" && { git ls-files -z -- "${inputs[@]}"; git ls-files -z --others --exclude-standard -- "${inputs[@]}"; if [ -f local.properties ]; then printf "local.properties\0"; fi; } \
  | xargs -0 stat -c '%Y %n' 2>/dev/null | sort -n | tail -1)
[ "$apk_time" -ge "${newest%% *}" ] || fail "APK ($(date -d "@$apk_time" '+%F %T')) is older than ${newest#* } ($(date -d "@${newest%% *}" '+%F %T')); rebuild"
echo "OK apk $(date -d "@$apk_time" '+%F %T') is newer than every build input at $(git -C "$root" rev-parse --short HEAD)"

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
