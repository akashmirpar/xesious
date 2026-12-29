#!/usr/bin/env bash
# Run the bridge inside tmux so it survives SSH disconnect / laptop sleep.
#
#   ./start.sh                  # start (or report already running)
#   tmux attach -t claude-tg    # watch logs / interact
#   Ctrl-b then d               # detach, leaves it running
#   tmux kill-session -t claude-tg   # stop
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# find_bun(), bridge_pids() and stop_bridges() live in lib.sh so every deploy script
# selects processes the same way. See the rule documented at the top of it.
# shellcheck source=lib.sh
. "$DIR/lib.sh"

# Derived from the directory so two deployments by one user never share a name.
# Cosmetic only — teardown identifies sessions by process, not by this string.
SESSION="${CLAUDE_TG_SESSION:-$(session_name_for "$DIR")}"

find_bun || { echo "ERROR: bun not on PATH" >&2; exit 1; }
[ -f "$DIR/.env" ] || { echo "ERROR: $DIR/.env missing (cp .env.example .env)" >&2; exit 1; }

# Optional: bring up the local Bot API server alongside the bridge (big files).
# Only starts the container — it never migrates the bot off the cloud API, since
# that's irreversible for 10 minutes. See ./local-api.sh migrate.
if grep -qE '^TG_LOCAL_API=(1|true|yes)' "$DIR/.env" 2>/dev/null; then
  "$DIR/local-api.sh" up || { echo "ERROR: local Bot API server failed to start" >&2; exit 1; }
fi

# "Is it already running?" is a question about the BRIDGE, not about tmux. The old
# check was `tmux has-session -t "$SESSION"`, which got it wrong twice over: a
# second deployment by the same user saw the first one's session and refused to
# start, reporting "Already running" for somebody else's bridge; and a session
# whose wrapper had died reported running while nothing served, so this script
# declined to fix the exact situation it exists to fix.
#
# And about the bridge ALONE: bridge_pids, not own_pids bun. The live server and a
# run's tools are buns of ours in this folder too, and with either of them up this
# said "Already running" and started nothing (see is_bridge_pid in lib.sh).
RUNNING="$(bridge_pids "$DIR")"
if [ -n "$RUNNING" ]; then
  OURSESS="$(tmux_own_sessions "$DIR" | head -1)"
  echo "Already running in $DIR (pid $(echo "$RUNNING" | tr '\n' ' ' | sed 's/ $//'))."
  if [ -n "$OURSESS" ]; then
    echo "Attach: tmux attach -t $OURSESS"
    echo "(to restart safely: ./update.sh)"
  else
    echo "(not inside a tmux session of ours — started in the foreground?)"
  fi
  exit 0
fi

# Kill only THIS instance's orphaned poller. Telegram allows one getUpdates per
# token; two => 409. The old loop compared cwd only, and its comment claimed a
# second instance in another directory "is never affected" as a property of the
# code — it was really a property of /proc permissions, and false under root.
# stop_own() requires owner AND cwd to match positively, and reports what it
# declined, so the guarantee is now actually in the code. stop_bridges is the same
# selection narrowed to bridge.ts: starting the bridge never stops a live call.
#
# TERM before KILL: -9 denies the old process any chance to close its long-poll
# cleanly, which is what provokes the very 409 the respawn wrapper below then
# waits 50s to clear. Give it 3s to exit politely, then insist.
stop_bridges "$DIR" TERM || true
for _ in 1 2 3; do [ -n "$(bridge_pids "$DIR")" ] || break; sleep 1; done
stop_bridges "$DIR" KILL >/dev/null 2>&1 || true
sleep 3  # let Telegram release the previous long-poll lock

# The supervisor loop lives in respawn.sh — it needs bash for PIPESTATUS, and tmux
# runs a session command through /bin/sh. PATH is passed explicitly because the
# tmux server's environment may predate this shell's.
tmux new-session -d -s "$SESSION" -c "$DIR" "PATH='$PATH' bash '$DIR/respawn.sh'"
echo "Started in tmux session '$SESSION'."
echo "Watch:  tmux attach -t $SESSION     Detach: Ctrl-b then d"
