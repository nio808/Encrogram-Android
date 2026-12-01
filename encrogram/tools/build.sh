#!/usr/bin/env bash
# One targeted Gradle build at a time, arm64 only, limited workers.
# Usage: encrogram/tools/build.sh <gradle task> [more tasks or flags]
#   e.g. encrogram/tools/build.sh :encrogram-core:compileDebugKotlin
#        encrogram/tools/build.sh :Encrogram_App:assembleAfatDebug
# Waits while any other Gradle or Xcode build runs on this Mac (ours or another project's),
# holds a lock so two agents never build at once, and logs the wall-clock time.
set -euo pipefail

cd "$(dirname "$0")/../.."   # telegram-android/
LOCK=/tmp/encrogram-build.lock
LOG=encrogram/build-times.log
[ $# -ge 1 ] || { echo "usage: $0 <gradle task> [...]" >&2; exit 2; }

other_build_running() {
  # A build is running if a Gradle client or xcodebuild process exists (idle daemons don't count).
  pgrep -f 'org.gradle.wrapper.GradleWrapperMain|org.gradle.launcher.GradleMain|xcodebuild' >/dev/null 2>&1
}

waited=0
until mkdir "$LOCK" 2>/dev/null; do
  [ $waited -eq 0 ] && echo "Another Encrogram build holds $LOCK; waiting..."
  sleep 10; waited=$((waited + 10))
  [ $waited -ge 3600 ] && { echo "Gave up after 1 h waiting for $LOCK" >&2; exit 3; }
done
trap 'rmdir "$LOCK" 2>/dev/null || true' EXIT

waited=0
while other_build_running; do
  [ $waited -eq 0 ] && echo "Another build is running on this Mac; waiting for it to finish..."
  sleep 15; waited=$((waited + 15))
  [ $waited -ge 3600 ] && { echo "Gave up after 1 h waiting for another build" >&2; exit 3; }
done

start=$(date +%s)
status=0
# The injected ABI makes AGP mark the APK testOnly (a phone refuses to install it from a file); testOnly=false undoes that.
# Telegram 13.4's gradle.properties still sets android.defaults.buildfeatures.buildconfig, which AGP 9 removed; on a fresh
# daemon AGP stops at the first module it configures. We never edit that file (AGENTS.md rule 2), so the build is told to
# skip that one option check instead. Stock upstream fails the same way without it (checked 2 December 2026).
./gradlew "$@" --max-workers=6 -Pandroid.injected.build.abi=arm64-v8a -Pandroid.injected.testOnly=false \
  -Pandroid.suppressUnsupportedOptionWarnings=android.defaults.buildfeatures.buildconfig --console=plain || status=$?
end=$(date +%s)
printf '%s\t%ss\texit=%s\t%s\n' "$(date '+%Y-%m-%d %H:%M')" "$((end - start))" "$status" "$*" >> "$LOG"
exit $status
