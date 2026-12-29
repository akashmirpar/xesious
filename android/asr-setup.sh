#!/usr/bin/env bash
# android/asr-setup.sh — what the app needs to hear the call on the phone itself.
#
# Builds tinyasr for Android (live/tinyasr: the same hearing as the server's) and puts it
# and its English + Farsi model into app/asr, which the next Gradle build packs into the
# APK (~32 MB more). Without it the app still builds, and the server does the hearing.
#
# Needs: live/tinyasr/setup.sh run once (it gets tinyasr's source and models), Rust with
# `rustup target add aarch64-linux-android`, and an Android NDK (ANDROID_NDK_HOME, or
# under the SDK: `sdkmanager "ndk;27.2.12479018"`).
#
# tinyasr is GPL-3.0-or-later, so an app built with it is too: give its source with it.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
CRATE="$HERE/../live/tinyasr"
SRC="$CRATE/vendor/tinyasr"
OUT="$HERE/app/asr"
WORK="${TINYASR_WORK:-$HOME/.xesious-tinyasr}"
API=30   # minSdk in app/build.gradle.kts
die() { printf 'asr-setup: %s\n' "$*" >&2; exit 1; }

command -v cargo >/dev/null || die "Rust is needed: https://rustup.rs"
[ -e "$SRC/Cargo.toml" ] || die "tinyasr's source is not here: run live/tinyasr/setup.sh first"
SDK="${ANDROID_HOME:-$(sed -n 's/^sdk\.dir=//p' "$HERE/local.properties" 2>/dev/null)}"
NDK="${ANDROID_NDK_HOME:-$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1)}"
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
[ -x "$BIN/aarch64-linux-android$API-clang" ] || die "no Android NDK found (ANDROID_NDK_HOME, or ndk/ in the SDK)"

echo "asr-setup: building for the phone"
( cd "$CRATE" && CARGO_TARGET_DIR="$WORK/target-android" \
  CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$BIN/aarch64-linux-android$API-clang" \
  CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-soname,libxesious_asr.so" \
  nice -n 15 cargo build --profile phone --lib --locked --target aarch64-linux-android -j 2 )

LIB="$WORK/target-android/aarch64-linux-android/phone/libxesious_asr.so"
# Only Android's own libraries may be asked for: anything else is missing on a phone.
need=$("$BIN/llvm-readelf" -d "$LIB" | sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p')
for n in $need; do case "$n" in libc.so|libm.so|libdl.so|liblog.so) ;; *) die "the library needs $n, which phones don't have" ;; esac; done

mkdir -p "$OUT/jniLibs/arm64-v8a" "$OUT/assets/asr"
install -m 644 "$LIB" "$OUT/jniLibs/arm64-v8a/libxesious_asr.so"
for m in en-fa.tzf silero_vad.onnx; do
  if [ -f "$SRC/models/$m.gz" ]; then gunzip -c "$SRC/models/$m.gz" >"$OUT/assets/asr/$m.new"
  elif [ -f "$SRC/models/$m" ]; then cp "$SRC/models/$m" "$OUT/assets/asr/$m.new"
  else die "no $m in tinyasr's models"; fi
  mv -f "$OUT/assets/asr/$m.new" "$OUT/assets/asr/$m"
done
echo "asr-setup: ready. Build the app: ./gradlew assembleDebug"
