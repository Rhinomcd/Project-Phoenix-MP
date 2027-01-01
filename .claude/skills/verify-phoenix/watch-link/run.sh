#!/usr/bin/env bash
# Runs the real watch WorkoutManager in a watch simulator with a healthy, dead, slow or recovering iPhone link.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
watch=$(git -C "$here" rev-parse --show-toplevel)/iosApp/PhoenixApp/PhoenixWatch
out=$(mktemp -d)
booted=
cleanup() {
  rm -rf "$out"
  [ -z "$booted" ] || xcrun simctl shutdown "$booted"
}
trap cleanup EXIT

sim=$(xcrun simctl list devices available | awk '/^-- /{w=/watchOS/} w && /Booted/' | grep -oE '[0-9A-F-]{36}' | head -1 || true)
if [ -z "$sim" ]; then
  sim=$(xcrun simctl list devices available | awk '/^-- /{w=/watchOS/} w' | grep -oE '[0-9A-F-]{36}' | head -1)
  xcrun simctl boot "$sim"
  booted=$sim
fi
xcrun simctl bootstatus "$sim" >/dev/null
xcrun -sdk watchsimulator swiftc -swift-version 5 -target "$(uname -m)-apple-watchos10.0-simulator" \
  -o "$out/watch-link" "$here/main.swift" "$watch/WorkoutManager.swift" "$watch/SetProgress.swift"
xcrun simctl spawn "$sim" "$out/watch-link"
