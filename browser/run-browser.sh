#!/usr/bin/env bash
# The bot's browser: Chromium on a virtual display, with a profile that is kept, and
# its DevTools port on localhost for the browser tools to attach to. Run by
# xesious-browser.service as the unprivileged user browser/setup.sh makes; installed
# to /opt/xesious-browser/ so that user can read it (the repository may sit in a home
# folder it cannot enter).
#
# One window at the top-left corner of the screen, and no window manager: the view
# (browser/view.sh) shows the screen, or the corner of it the window is sized to.
set -uo pipefail
DISPLAY_NO="${BROWSER_DISPLAY:-77}"
SCREEN="${BROWSER_SCREEN:-1280x900}"
PORT="${BROWSER_CDP_PORT:-9223}"
PROFILE="${BROWSER_PROFILE:-$HOME/profile}"
CHROME="${BROWSER_CHROME:-$(ls -d /opt/xesious-browser/ms-playwright/chromium-*/chrome-linux*/chrome 2>/dev/null | sort -V | tail -1)}"
[ -x "$CHROME" ] || { echo "[browser] no Chromium under /opt/xesious-browser/ms-playwright: run browser/setup.sh" >&2; exit 1; }
mkdir -p "$PROFILE"

Xvfb ":$DISPLAY_NO" -screen 0 "${SCREEN}x24" -nolisten tcp &
XVFB=$!
trap 'kill "$XVFB" 2>/dev/null' EXIT
for _ in $(seq 1 50); do [ -S "/tmp/.X11-unix/X$DISPLAY_NO" ] && break; sleep 0.1; done
[ -S "/tmp/.X11-unix/X$DISPLAY_NO" ] || { echo "[browser] the virtual display :$DISPLAY_NO did not start" >&2; exit 1; }

# A profile left locked by a Chromium that was killed would stop this one from starting.
rm -f "$PROFILE/SingletonLock" "$PROFILE/SingletonSocket" "$PROFILE/SingletonCookie"

# Chromium keeps its own sandbox (this user is not root, and the kernel allows it
# user namespaces), so a page that breaks out of the renderer is still not root.
# No --enable-automation: sites see an ordinary browser, which is what lets a person
# log in to them. --password-store=basic: there is no keyring to ask.
DISPLAY=":$DISPLAY_NO" "$CHROME" \
  --user-data-dir="$PROFILE" \
  --remote-debugging-port="$PORT" --remote-debugging-address=127.0.0.1 \
  --window-position=0,0 --window-size="${SCREEN/x/,}" \
  --no-first-run --no-default-browser-check --password-store=basic \
  --hide-crash-restore-bubble --disable-gpu --lang=en-US \
  about:blank
echo "[browser] Chromium exited ($?)"
