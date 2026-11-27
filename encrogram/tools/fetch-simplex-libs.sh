#!/usr/bin/env bash
# Fetches the SimpleX native libraries used by :encrogram-core (MVP shortcut: prebuilt, not our own build).
#
# Source: the official SimpleX Chat v7.1.4 release APK for arm64 (chat core simplex-chat-7.1.4.0, stable, 14 Nov 2026),
# pinned by SHA-256. Only three libraries are taken from it:
#   libsimplex.so  Haskell chat core (GHC RTS, SQLCipher and OpenSSL linked statically)
#   libsupport.so  Haskell android-support (line buffering)
#   libapp-lib.so  JNI glue exporting Java_chat_simplex_common_platform_CoreKt_*
# They land in encrogram/core/src/main/jniLibs/arm64-v8a/ (git-ignored). The APK is deleted afterwards.
#
# Usage: encrogram/tools/fetch-simplex-libs.sh        (needs: gh, unzip, shasum)
set -euo pipefail

TAG=v7.1.4
REPO=simplex-chat/simplex-chat
ASSET=simplex-aarch64.apk
APK_SHA256=6339d21c530ebbd6e8bbab34d29a7de874f1c579ee3df7a5d360ff56f7b0df42
LIBS=(libsimplex.so libsupport.so libapp-lib.so)
# Checksums of the libraries as extracted from the APK above (second line of defence).
LIB_SHA256_libsimplex=84fb5ddc215b58f83d15573ecf335adf824552ad385be4beb40245589ebfbf8b
LIB_SHA256_libsupport=acbabf60244517ec227f84afdbb166c7f2d00e31274d229bbba70926ff240f36
LIB_SHA256_libapp_lib=cf1ee0d92a24cf6afdb56bc63d5b370155d25716c925dc4e18f842aaf9a54273

cd "$(dirname "$0")/.."   # encrogram/
DEST="core/src/main/jniLibs/arm64-v8a"

for tool in gh unzip shasum; do
  command -v "$tool" >/dev/null 2>&1 || { echo "missing tool: $tool" >&2; exit 2; }
done

TMP="$(mktemp -d "${TMPDIR:-/tmp}/encrogram-simplex-libs.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT

echo "Downloading $ASSET from $REPO $TAG ..."
gh release download "$TAG" -R "$REPO" -p "$ASSET" -D "$TMP"

actual="$(shasum -a 256 "$TMP/$ASSET" | awk '{print $1}')"
if [ "$actual" != "$APK_SHA256" ]; then
  echo "SHA-256 mismatch for $ASSET: expected $APK_SHA256, got $actual" >&2
  exit 1
fi
echo "APK checksum OK"

mkdir -p "$TMP/out"
unzip -q -j -o "$TMP/$ASSET" $(printf 'lib/arm64-v8a/%s ' "${LIBS[@]}") -d "$TMP/out"

for lib in "${LIBS[@]}"; do
  var="LIB_SHA256_$(echo "${lib%.so}" | tr '-' '_')"
  expected="${!var}"
  got="$(shasum -a 256 "$TMP/out/$lib" | awk '{print $1}')"
  if [ "$got" != "$expected" ]; then
    echo "SHA-256 mismatch for $lib: expected $expected, got $got" >&2
    exit 1
  fi
done

mkdir -p "$DEST"
for lib in "${LIBS[@]}"; do
  mv -f "$TMP/out/$lib" "$DEST/$lib"
done
echo "Installed ${LIBS[*]} into encrogram/$DEST"
# The APK and temp dir are removed by the EXIT trap.
