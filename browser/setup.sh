#!/usr/bin/env bash
# A browser for the bot: one Chromium on this server that Claude drives from any topic
# (open a page, click, type, read it, take a picture of it), with a profile that is
# kept, so a site a person logged in to stays logged in.
#
#   browser/setup.sh           # install, start and register it (as root; ~450 MB)
#   browser/setup.sh --check   # say what is there, change nothing
#   browser/view.sh on         # then: a private link to see the browser and log in by hand
#
# What it sets up:
#   - a system user, xesious-browser, that the browser runs as: a page is never root,
#     and Chromium keeps its own sandbox. Its profile is /var/lib/xesious-browser.
#   - Chrome for Testing, the build Playwright's tools expect, and noVNC for the view,
#     in /opt/xesious-browser. Both pinned; noVNC's download is checked.
#   - xesious-browser.service: Xvfb and Chromium (browser/run-browser.sh), restarted if
#     they stop, started at boot, with a ceiling on memory.
#   - Playwright's MCP server (@playwright/mcp, Apache-2.0) in $XESIOUS_DATA/browser/mcp,
#     registered with Claude Code for this user as "browser". It attaches to the running
#     Chromium over its DevTools port, so every topic and the view share one browser.
#
# What is open afterwards: nothing to the network. The DevTools port (9223) is on
# localhost with no password, which is all a browser offers: any process on this
# machine can drive the browser and whatever it is logged in to. Do not set this up on
# a server other people have accounts on.
#
# Claude asks before each browser action unless the tools are allowed: add "mcp__browser"
# to TG_ALLOWED_TOOLS in .env to let them through. A page Claude reads can try to give it
# instructions, and with a logged-in account behind it that matters: allow the tools only
# if you would hand the same account to the topics that will use it.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DATA="${XESIOUS_DATA:-$HOME/xesious-data}"
OPT=/opt/xesious-browser
VAR=/var/lib/xesious-browser
RUN_AS=xesious-browser
UNIT=xesious-browser.service
PORT="${BROWSER_CDP_PORT:-9223}"
MCP_VERSION=0.0.88
NOVNC_VERSION=1.6.0
NOVNC_SHA=5066103959ef4e9b10f37e5a148627360dd8414e4cf8a7db92bdbd022e728aaa
MCP_DIR="$DATA/browser/mcp"
MCP_CLI="$MCP_DIR/node_modules/@playwright/mcp/cli.js"
# Where the tools keep what they save (page snapshots, screenshots): one folder, with a
# ceiling, and not a .playwright-mcp folder in whatever directory a topic works in.
MCP_OUT="$DATA/browser/output"
MCP_ARGS=(--cdp-endpoint "http://127.0.0.1:$PORT" --output-dir "$MCP_OUT" --output-max-size 209715200)
CHECK=0; [ "${1:-}" = "--check" ] && CHECK=1

say() { echo "[browser] $*"; }
have() { command -v "$1" >/dev/null 2>&1; }
mcp_version() { node -e "console.log(require('$MCP_DIR/node_modules/@playwright/mcp/package.json').version)" 2>/dev/null || true; }
chrome() { ls -d "$OPT"/ms-playwright/chromium-*/chrome-linux*/chrome 2>/dev/null | sort -V | tail -1; }
registered() { have claude && claude mcp get browser >/dev/null 2>&1; }
# Registered with the command line this script would give it now.
registered_as_wanted() { claude mcp get browser 2>/dev/null | grep -qF "Args: $MCP_CLI ${MCP_ARGS[*]}"; }

if [ "$CHECK" = 1 ]; then
  for p in Xvfb x11vnc websockify node; do have "$p" && say "$p: $(command -v "$p")" || say "$p: missing"; done
  id "$RUN_AS" >/dev/null 2>&1 && say "user $RUN_AS: there" || say "user $RUN_AS: missing"
  [ -n "$(mcp_version)" ] && say "Playwright MCP: $(mcp_version) (wanted $MCP_VERSION)" || say "Playwright MCP: missing"
  [ -n "$(chrome)" ] && say "Chromium: $("$(chrome)" --version 2>/dev/null)" || say "Chromium: missing"
  [ -f "$OPT/novnc/vnc.html" ] && say "noVNC: $(cat "$OPT/novnc/VERSION" 2>/dev/null)" || say "noVNC: missing"
  systemctl is-active --quiet "$UNIT" 2>/dev/null && say "$UNIT: running" || say "$UNIT: not running"
  curl -fsS --max-time 3 "http://127.0.0.1:$PORT/json/version" >/dev/null 2>&1 && say "DevTools port $PORT: answering" || say "DevTools port $PORT: not answering"
  registered && say "Claude Code: the \"browser\" tools are registered" || say "Claude Code: the \"browser\" tools are not registered"
  exit 0
fi

[ "$(id -u)" = 0 ] || { echo "ERROR: run as root: it makes a system user and a service" >&2; exit 1; }
have systemctl || { echo "ERROR: needs systemd (the browser runs as a service)" >&2; exit 1; }
have node && have npm || { echo "ERROR: needs node and npm (Playwright's MCP server runs on node)" >&2; exit 1; }

# 1. The virtual display and the two halves of the view.
MISSING=()
have Xvfb || MISSING+=(xvfb); have x11vnc || MISSING+=(x11vnc); have websockify || MISSING+=(websockify)
if [ "${#MISSING[@]}" -gt 0 ]; then
  have apt-get || { echo "ERROR: install ${MISSING[*]} first (no apt-get here)" >&2; exit 1; }
  say "installing ${MISSING[*]}…"
  DEBIAN_FRONTEND=noninteractive apt-get install -y -q --no-install-recommends "${MISSING[@]}" >/dev/null
fi

# 2. The user the browser runs as, and where its profile is kept.
id "$RUN_AS" >/dev/null 2>&1 || { useradd --system --home-dir "$VAR" --shell /usr/sbin/nologin "$RUN_AS"; say "made the user $RUN_AS"; }
install -d -o "$RUN_AS" -g "$RUN_AS" -m 700 "$VAR"
install -d -m 755 "$OPT"

# 3. Playwright's MCP server, at one version.
if [ "$(mcp_version)" != "$MCP_VERSION" ]; then
  say "installing @playwright/mcp $MCP_VERSION…"
  mkdir -p "$MCP_DIR"
  [ -f "$MCP_DIR/package.json" ] || printf '{"name":"xesious-browser-mcp","private":true}\n' > "$MCP_DIR/package.json"
  ( cd "$MCP_DIR" && npm install --no-audit --no-fund --save-exact "@playwright/mcp@$MCP_VERSION" >/dev/null )
fi

# 4. The Chromium build that version of Playwright expects, where the browser's user can read it.
PLAYWRIGHT_BROWSERS_PATH="$OPT/ms-playwright" node "$MCP_DIR/node_modules/playwright-core/cli.js" install --no-shell chromium >/dev/null
CHROME="$(chrome)"; [ -x "$CHROME" ] || { echo "ERROR: Chromium did not install under $OPT/ms-playwright" >&2; exit 1; }
if ldd "$CHROME" 2>/dev/null | grep -q 'not found'; then
  say "Chromium is missing system libraries:"; ldd "$CHROME" | grep 'not found' | sed 's/^/[browser]   /'
  echo "ERROR: install them with: node $MCP_DIR/node_modules/playwright-core/cli.js install-deps chromium" >&2; exit 1
fi

# 5. noVNC, the page the view is seen through: one release, its download checked.
if [ "$(cat "$OPT/novnc/VERSION" 2>/dev/null)" != "$NOVNC_VERSION" ]; then
  say "fetching noVNC $NOVNC_VERSION…"
  WORK=$(mktemp -d); trap 'rm -rf "$WORK"' EXIT
  curl -fsSL "https://github.com/novnc/noVNC/archive/refs/tags/v$NOVNC_VERSION.tar.gz" -o "$WORK/novnc.tgz"
  echo "$NOVNC_SHA  $WORK/novnc.tgz" | sha256sum -c --quiet - || { echo "ERROR: noVNC $NOVNC_VERSION: checksum mismatch" >&2; exit 1; }
  mkdir "$WORK/novnc"
  # Only what the page loads: not the tests, the build scripts or the snap packaging.
  tar -xzf "$WORK/novnc.tgz" -C "$WORK/novnc" --strip-components=1 \
    "noVNC-$NOVNC_VERSION/vnc.html" "noVNC-$NOVNC_VERSION/app" "noVNC-$NOVNC_VERSION/core" \
    "noVNC-$NOVNC_VERSION/vendor" "noVNC-$NOVNC_VERSION/LICENSE.txt" \
    "noVNC-$NOVNC_VERSION/defaults.json" "noVNC-$NOVNC_VERSION/mandatory.json" "noVNC-$NOVNC_VERSION/package.json"
  echo "$NOVNC_VERSION" > "$WORK/novnc/VERSION"
  chmod -R a+rX "$WORK/novnc"
  rm -rf "$OPT/novnc.old"; [ -d "$OPT/novnc" ] && mv "$OPT/novnc" "$OPT/novnc.old"
  mv "$WORK/novnc" "$OPT/novnc"; rm -rf "$OPT/novnc.old"
fi

# The view's door: the page its link opens, which hands the token on to noVNC (view.html).
cmp -s "$HERE/view.html" "$OPT/novnc/index.html" || install -m 644 "$HERE/view.html" "$OPT/novnc/index.html"

# 6. The service.
CHANGED=0
for f in run-browser.sh run-view.sh; do
  cmp -s "$HERE/$f" "$OPT/$f" || { install -m 755 "$HERE/$f" "$OPT/$f"; CHANGED=1; }
done
cmp -s "$HERE/$UNIT" "/etc/systemd/system/$UNIT" || { install -m 644 "$HERE/$UNIT" "/etc/systemd/system/$UNIT"; systemctl daemon-reload; CHANGED=1; }
systemctl enable --quiet "$UNIT"
if [ "$CHANGED" = 1 ] && systemctl is-active --quiet "$UNIT"; then say "restarting the browser (its scripts changed)…"; systemctl restart "$UNIT"; else systemctl start "$UNIT"; fi
for _ in $(seq 1 40); do curl -fsS --max-time 2 "http://127.0.0.1:$PORT/json/version" >/dev/null 2>&1 && break; sleep 0.5; done
curl -fsS --max-time 2 "http://127.0.0.1:$PORT/json/version" >/dev/null 2>&1 || { echo "ERROR: the browser did not come up: journalctl -u $UNIT -n 30" >&2; exit 1; }
say "the browser is running: $("$CHROME" --version 2>/dev/null)"

# 7. The tools, for every Claude Code run of this user (the bot's topics included).
if have claude; then
  mkdir -p "$MCP_OUT"
  if registered && registered_as_wanted; then say "Claude Code already has the \"browser\" tools"
  else
    registered && claude mcp remove browser --scope user >/dev/null
    claude mcp add --scope user browser -- "$(command -v node)" "$MCP_CLI" "${MCP_ARGS[@]}" >/dev/null
    say "registered the \"browser\" tools with Claude Code"
  fi
else
  say "claude is not on PATH: register the tools yourself:"
  say "  claude mcp add --scope user browser -- node $MCP_CLI ${MCP_ARGS[*]}"
fi

cat <<EOF
[browser] done.
[browser] For the view (browser/view.sh on), the web server in front of the live page needs
[browser] this beside its other locations, then a reload:
    location ^~ /_browser/ {
        proxy_pass http://127.0.0.1:${BROWSER_VIEW_PORT:-6077}/;
        proxy_http_version 1.1;
        proxy_set_header Upgrade \$http_upgrade;
        proxy_set_header Connection \$connection_upgrade;
        proxy_set_header Host \$host;
        proxy_read_timeout 3600s;
        proxy_send_timeout 3600s;
        add_header Referrer-Policy "no-referrer" always;
        add_header Cache-Control "no-store" always;
    }
EOF
