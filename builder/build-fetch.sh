#!/usr/bin/env bash
# Standalone installer transport. The trusted module supplies this read-only DEX.
set -euo pipefail
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
bt=$(find "$sdk/build-tools" -name d8 -type f | sort -V | tail -1)
lib=$(find "$sdk/platforms" -name android.jar -type f | sort -V | tail -1)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
javac --release 8 -d "$tmp" "$(dirname "$0")/AssetFetch.java"
"$bt" --release --min-api 26 --lib "$lib" --output "$1" "$tmp/com/paras/tailbridge/AssetFetch.class"
unzip -tq "$1" classes.dex
