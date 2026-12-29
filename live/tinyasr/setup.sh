#!/usr/bin/env bash
# live/tinyasr/setup.sh — hear live calls on this server with tinyasr, instead of Soniox.
#
# Builds xesious-tinyasr (this folder) against tinyasr's source, pinned, and puts it and
# its models (English + Farsi, language identification, voice detection: ~75 MB
# unpacked) into state/tinyasr, where live/server.ts looks. Then the page offers it
# ("How the call listens" → Hears with), and LIVE_STT=tinyasr in .env makes it the default.
#
# Needs Rust (https://rustup.rs) and git, and about 500 MB free while it builds (the
# source and its build, ~80 MB, are kept in ~/.xesious-tinyasr for the next update).
# The Android app has the same hearing built in: android/asr-setup.sh, after this.
# tinyasr is GPL-3.0-or-later (github.com/dkaraush/tinyasr), and so is this helper; it
# runs as its own process, the server only talks to it over a pipe.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
REPO="${TINYASR_REPO:-https://github.com/dkaraush/tinyasr.git}"
PIN="${TINYASR_PIN:-39021c5}"
WORK="${TINYASR_WORK:-$HOME/.xesious-tinyasr}"
OUT="${LIVE_TINYASR_DIR:-$ROOT/state/tinyasr}"
# en-fa: the one model with both English and Farsi; tinylid tells them apart.
MODELS=(en-fa.tzf silero_vad.onnx tinylid.bin)

say() { printf '\033[1m%s\033[0m\n' "$*"; }
die() { printf 'setup: %s\n' "$*" >&2; exit 1; }

command -v git >/dev/null || die "git is needed"
command -v cargo >/dev/null || die "Rust is needed: https://rustup.rs (then run this again)"
free_mb=$(df -Pm "$(dirname "$WORK")" | awk 'NR==2 {print $4}')
[ "${free_mb:-0}" -ge 500 ] || die "only ${free_mb} MB free where it builds ($WORK): it needs about 500 MB"

# The source at the pinned commit, with only the models used here: the repo holds
# 1.3 GB of models for 75 languages, fetched only as checked out.
mkdir -p "$WORK"
src="$WORK/tinyasr"
if [ ! -d "$src/.git" ]; then
  rm -rf "$src"
  say "tinyasr: getting its source ($PIN)"
  git clone --quiet --filter=blob:none --no-checkout "$REPO" "$src"
fi
want=('/*' '!/models/*')
for m in "${MODELS[@]}"; do want+=("/models/$m" "/models/$m.gz"); done
git -C "$src" sparse-checkout set --no-cone "${want[@]}" >/dev/null
git -C "$src" fetch --quiet origin 2>/dev/null || true
git -C "$src" -c advice.detachedHead=false checkout --quiet "$PIN"

mkdir -p "$HERE/vendor"
ln -sfn "$src" "$HERE/vendor/tinyasr"

say "tinyasr: building the helper (a few minutes, at low priority)"
( cd "$HERE" && CARGO_TARGET_DIR="$WORK/target" nice -n 15 cargo build --release --locked -j 2 )

mkdir -p "$OUT/models"
install -m 755 "$WORK/target/release/xesious-tinyasr" "$OUT/xesious-tinyasr.new"
mv -f "$OUT/xesious-tinyasr.new" "$OUT/xesious-tinyasr"
for m in "${MODELS[@]}"; do
  if [ -f "$src/models/$m.gz" ]; then gunzip -c "$src/models/$m.gz" >"$OUT/models/$m.new"
  elif [ -f "$src/models/$m" ]; then cp "$src/models/$m" "$OUT/models/$m.new"
  else die "no $m in tinyasr's models"; fi
  mv -f "$OUT/models/$m.new" "$OUT/models/$m"
done

say "tinyasr: checking it hears"
first=$("$OUT/xesious-tinyasr" --models "$OUT/models" </dev/null 2>&1 | head -1 || true)
case "$first" in *'"t":"ready"'*) ;; *) die "the helper did not start: $first" ;; esac

say "Done: $OUT"
echo "Restart the live server to offer it. To hear every call with it unless someone picks Soniox on the page, put LIVE_STT=tinyasr in .env."
