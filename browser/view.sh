#!/usr/bin/env bash
# See the bot's browser and use it by hand, from a phone or a computer: to log in to a
# site, pass a captcha, type a code. A private link, good for a while, then gone.
#
#   browser/view.sh on [minutes] [phone|desktop] [url]   # default: 20 minutes, phone
#   browser/view.sh off
#   browser/view.sh status
#
# "phone" makes the browser's window phone-sized (500x900) and shows only that, so a
# page is readable on a phone without zooming; "desktop" shows the whole screen. With
# a url, that page is opened first. When the view ends the window gets the screen back.
#
# How it is kept private. The link carries a token made for this one view; the
# websocket behind the page opens only with it (websockify's TokenFile), and it is
# deleted when the view ends: by `off`, or by systemd when the minutes are up, whatever
# happened to this script meanwhile. Nothing listens between views. Whoever has the
# link while it is on has the browser, and every account it is logged in to: send it
# to nobody.
#
# Needs browser/setup.sh run once, and the web server passing /_browser/ on (setup.sh
# prints the block).
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
UNIT=xesious-browser-view
RUN_AS=xesious-browser
RUN=/run/xesious-browser
SCREEN="${BROWSER_SCREEN:-1280x900}"
PHONE="${BROWSER_PHONE:-500x900}"
PORT="${BROWSER_CDP_PORT:-9223}"
WEB_PORT="${BROWSER_VIEW_PORT:-6077}"
VNC_PORT="${BROWSER_VNC_PORT:-5977}"
BUN="${BUN:-$(command -v bun || echo "$HOME/.bun/bin/bun")}"
say() { echo "[browser] $*"; }
die() { echo "ERROR: $*" >&2; exit 1; }

# Where the page is reached: BROWSER_VIEW_URL, or the live page's address from .env.
base_url() {
  local u="${BROWSER_VIEW_URL:-}"
  [ -n "$u" ] || u="$(sed -n 's/^LIVE_URL=//p' "$HERE/../.env" 2>/dev/null | head -1 | tr -d "\"'[:space:]")"
  printf '%s' "${u%/}"
}

stop_view() {
  systemctl stop "$UNIT" 2>/dev/null || true
  systemctl reset-failed "$UNIT" 2>/dev/null || true
  rm -f "$RUN/tokens" "$RUN/until"
}

case "${1:-}" in
on)
  shift
  MIN=20; MODE=phone; URL=""
  for a in "$@"; do
    case "$a" in
      phone|desktop) MODE="$a" ;;
      http://*|https://*) URL="$a" ;;
      *[!0-9]*|'') die "not understood: $a   (usage: view.sh on [minutes] [phone|desktop] [url])" ;;
      *) MIN="$a" ;;
    esac
  done
  [ "$MIN" -ge 1 ] && [ "$MIN" -le 120 ] || die "minutes: 1 to 120"
  [ "$(id -u)" = 0 ] || die "run as root"
  BASE="$(base_url)"; [ -n "$BASE" ] || die "no address for the view: set BROWSER_VIEW_URL, or LIVE_URL in .env"
  curl -fsS --max-time 3 "http://127.0.0.1:$PORT/json/version" >/dev/null 2>&1 || die "the browser is not running: systemctl start xesious-browser (or browser/setup.sh)"

  stop_view
  TOKEN="$(tr -d '-' < /proc/sys/kernel/random/uuid)"
  install -d -o root -g "$RUN_AS" -m 750 "$RUN"
  ( umask 027; printf '%s: 127.0.0.1:%s\n' "$TOKEN" "$VNC_PORT" > "$RUN/tokens" ); chgrp "$RUN_AS" "$RUN/tokens"
  date -d "+$MIN minutes" '+%H:%M %Z' > "$RUN/until"

  CLIP=""
  if [ "$MODE" = phone ]; then "$BUN" "$HERE/window.ts" size "$PHONE" >/dev/null; CLIP="$PHONE+0+0"
  else "$BUN" "$HERE/window.ts" size "$SCREEN" >/dev/null; fi
  [ -z "$URL" ] || "$BUN" "$HERE/window.ts" open "$URL" >/dev/null

  # Its own unit, so the end does not depend on this script: when the time is up
  # systemd stops it, takes the token away and gives the window the screen back.
  systemd-run --quiet --collect --unit="$UNIT" --uid="$RUN_AS" --gid="$RUN_AS" \
    -p RuntimeMaxSec="$((MIN * 60))" -p MemoryMax=300M -p Nice=5 \
    -p "ExecStopPost=+/bin/rm -f $RUN/tokens $RUN/until" \
    -p "ExecStopPost=-+$BUN $HERE/window.ts size $SCREEN" \
    /opt/xesious-browser/run-view.sh $CLIP
  for _ in $(seq 1 40); do
    curl -fsS --max-time 2 -o /dev/null "http://127.0.0.1:$WEB_PORT/vnc.html" 2>/dev/null && break; sleep 0.25
  done
  curl -fsS --max-time 2 -o /dev/null "http://127.0.0.1:$WEB_PORT/vnc.html" 2>/dev/null || { stop_view; die "the view did not start: journalctl -u $UNIT -n 20"; }
  say "the view is on until $(cat "$RUN/until") ($MODE). Its link, for you alone:"
  # Letters and digits only: a link with %-codes in it arrived encoded twice (view.html).
  echo "$BASE/_browser/?t=$TOKEN"
  ;;
off)
  [ "$(id -u)" = 0 ] || die "run as root"
  systemctl is-active --quiet "$UNIT" && { stop_view; say "the view is off"; } || { stop_view; say "no view was on"; }
  ;;
status)
  if systemctl is-active --quiet "$UNIT"; then say "the view is on until $(cat "$RUN/until" 2>/dev/null || echo '?')"
  else say "no view is on"; fi
  curl -fsS --max-time 3 "http://127.0.0.1:$PORT/json/version" >/dev/null 2>&1 && say "the browser is running" || say "the browser is NOT running"
  ;;
*)
  sed -n '2,8p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
