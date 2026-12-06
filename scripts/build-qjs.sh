#!/usr/bin/env bash
# Cross-compiles the QuickJS-ng `qjs` command-line tool for Android and installs it as
# app/src/main/jniLibs/<abi>/libqjs.so.
#
# Why: yt-dlp needs a JavaScript runtime to solve YouTube's signature challenges, and Android only
# lets an app execute files from its native library directory (jniLibs), not from app storage.
# Gradle packages anything named lib*.so there; the clipper finds it at <nativeLibraryDir>/libqjs.so.
#
# Needs: Android NDK (ANDROID_NDK_ROOT / ANDROID_NDK_HOME), cmake, git.
set -euo pipefail

QJS_TAG="${QJS_TAG:-v0.18.0}"
API="${ANDROID_API:-26}"
ABIS="${QJS_ABIS:-arm64-v8a x86_64}"          # keep in sync with ndk.abiFilters in app/build.gradle.kts
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="${QJS_WORK:-$ROOT/build/qjs}"
SRC="$WORK/src"

NDK="${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}}"
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "error: set ANDROID_NDK_ROOT to an installed Android NDK" >&2
  exit 1
fi
BIN="$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/bin | head -n1)"
STRIP="$BIN/llvm-strip"
READELF="$BIN/llvm-readelf"

if [ ! -d "$SRC/.git" ]; then
  mkdir -p "$WORK"
  git clone --quiet --depth 1 --branch "$QJS_TAG" https://github.com/quickjs-ng/quickjs "$SRC"
fi

for ABI in $ABIS; do
  echo "== QuickJS-ng $QJS_TAG for $ABI (android-$API)"
  B="$WORK/build-$ABI"
  cmake -S "$SRC" -B "$B" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM="android-$API" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_EXE_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
    -DQJS_ENABLE_INSTALL=OFF \
    -DQJS_BUILD_EXAMPLES=OFF >/dev/null
  cmake --build "$B" --target qjs_exe -j"$(nproc 2>/dev/null || echo 2)"

  OUT="$ROOT/app/src/main/jniLibs/$ABI"
  mkdir -p "$OUT"
  cp "$B/qjs" "$OUT/libqjs.so"
  "$STRIP" "$OUT/libqjs.so"

  # Sanity checks: right CPU, position-independent, 16 KB page aligned (required on Android 15+ devices).
  HDR="$("$READELF" -h "$OUT/libqjs.so")"
  case "$ABI" in
    arm64-v8a) echo "$HDR" | grep -q "AArch64" || { echo "error: $ABI binary is not AArch64" >&2; exit 1; } ;;
    x86_64)    echo "$HDR" | grep -q "X86-64"  || { echo "error: $ABI binary is not x86-64" >&2; exit 1; } ;;
  esac
  echo "$HDR" | grep -Eq "Type:.*DYN" || { echo "error: $ABI binary is not PIE" >&2; exit 1; }
  for align in $("$READELF" -lW "$OUT/libqjs.so" | awk '$1=="LOAD" {print $NF}'); do
    if [ $((align)) -lt 16384 ]; then
      echo "error: $ABI binary has a LOAD segment aligned to $align (< 16384)" >&2
      exit 1
    fi
  done
  ls -l "$OUT/libqjs.so"
done
echo "QuickJS installed into app/src/main/jniLibs/"
