#!/usr/bin/env bash
# The view of the bot's browser, while one is open (browser/view.sh on): x11vnc on the
# virtual display, and websockify in front of it serving noVNC and its websocket, both
# on localhost. Run as the browser's own user in a unit that systemd stops when the
# view's time is up. Installed to /opt/xesious-browser/ beside run-browser.sh.
#
#   run-view.sh [WxH+X+Y]     the part of the screen to show (default: all of it)
#
# The websocket is opened only with the token in /run/xesious-browser/tokens
# (websockify's TokenFile: "token: host:port"), which view.sh writes for each view.
set -uo pipefail
CLIP="${1:-}"
DISPLAY_NO="${BROWSER_DISPLAY:-77}"
VNC_PORT="${BROWSER_VNC_PORT:-5977}"
WEB_PORT="${BROWSER_VIEW_PORT:-6077}"
TOKENS="${BROWSER_TOKENS:-/run/xesious-browser/tokens}"
NOVNC="${BROWSER_NOVNC:-/opt/xesious-browser/novnc}"

x11vnc -display ":$DISPLAY_NO" -listen 127.0.0.1 -noipv6 -rfbport "$VNC_PORT" \
  -forever -shared -nopw -norc -quiet -repeat ${CLIP:+-clip "$CLIP"} &
VNC=$!
websockify --web "$NOVNC" --token-plugin TokenFile --token-source "$TOKENS" "127.0.0.1:$WEB_PORT" &
WEB=$!
trap 'kill "$VNC" "$WEB" 2>/dev/null' EXIT
wait -n "$VNC" "$WEB"
echo "[browser] the view ended"
