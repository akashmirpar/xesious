#!/usr/bin/env bash
# Tier 0 — unit tests for lib.sh, the deploy scripts' process-selection primitives.
#
# This is the tier the project did not have. Tiers 1-3 all exercise TypeScript;
# nothing covered the shell, which is precisely where a mistake kills someone
# else's bot. These are the rules worth pinning, since every one of them was
# broken in at least one script:
#   * a process must be OURS (uid) and in OUR directory before it is ever signalled
#   * an unreadable /proc entry means "not mine", not "probably fine"
#   * an empty directory argument must select NOTHING, never everything
#
# Hermetic and safe to run on a box with live bridges: every process it creates
# is a throwaway `sleep` in a temp directory, and every assertion is scoped to
# those temp directories, so a real bridge (whose cwd is the repo) is never
# selected, never signalled, and never even a candidate. Run with:
#   bash test/shell/run.sh
set -uo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
ROOT="$PWD"
# shellcheck source=../../lib.sh
. ./lib.sh

PASS=0; FAIL=0
ok()  { printf '  \033[32m[PASS]\033[0m %s\n' "$1"; PASS=$((PASS + 1)); }
no()  { printf '  \033[31m[FAIL]\033[0m %s\n' "$1"; FAIL=$((FAIL + 1)); }
is()  { [ "$2" = "$3" ] && ok "$1" || no "$1 — want '$3', got '$2'"; }
yes_() { if "${@:2}" >/dev/null 2>&1; then ok "$1"; else no "$1 — expected success"; fi; }
not_() { if "${@:2}" >/dev/null 2>&1; then no "$1 — expected failure"; else ok "$1"; fi; }
has()  { case " $2 " in *" $3 "*) ok "$1" ;; *) no "$1 — '$3' not in '$2'" ;; esac; }
hasnt(){ case " $2 " in *" $3 "*) no "$1 — '$3' unexpectedly in '$2'" ;; *) ok "$1" ;; esac; }

TMP=$(mktemp -d /tmp/xesious-shelltest-XXXXXX)
BIN="$TMP/bin"; DIR_A="$TMP/a"; DIR_B="$TMP/b"
mkdir -p "$BIN" "$DIR_A" "$DIR_B"
SPAWNED=(); TMUX_SESSIONS=()
cleanup() {
  local p sess
  for p in "${SPAWNED[@]:-}"; do [ -n "$p" ] && kill -9 "$p" 2>/dev/null; done
  # Only ever the sessions this file created, by the exact names it chose.
  for sess in "${TMUX_SESSIONS[@]:-}"; do [ -n "$sess" ] && tmux kill-session -t "$sess" 2>/dev/null; done
  rm -rf "$TMP"
}
trap cleanup EXIT

# Real processes named `bun` and `claude`, so pgrep -x matches for real rather
# than against a mock. Copies of stock binaries: /proc/<pid>/comm is the
# executable's basename, so a copy of `sleep` called `claude` IS a claude to
# every selector under test.
#
# Two flavours of fake bun, because they need different binaries. A *bare* bun
# must simply stay alive, so it is a copy of `sleep`. A *busy* bun must fork a
# child, so it is a copy of `bash`. Using bash for both is what a first draft of
# this file did, and `bash 300` reads 300 as a script filename and exits
# immediately — the fake was dead before any assertion ran, which made two
# checks pass for entirely the wrong reason.
BIN_BUSY="$TMP/bin-busy"; mkdir -p "$BIN_BUSY"
cp "$(command -v sleep)" "$BIN/claude"
cp "$(command -v sleep)" "$BIN/bun"
cp "$(command -v bash)"  "$BIN_BUSY/bun"

# Both spawners set REPLY rather than echoing, and both redirect the child's
# stdout. Two bash traps, either of which makes this file hang or leak:
#   * a backgrounded process inherits the command substitution's pipe, so
#     `p=$(spawn_in …)` blocks until the 300s sleep exits, not until it starts;
#   * `SPAWNED+=(…)` inside `$( )` runs in a subshell, so the parent's cleanup
#     array stays empty and every fake process outlives the run.
spawn_in() {  # <dir> <name>; sets REPLY to the pid of a bare process (no children)
  ( cd "$1" && exec "$BIN/$2" 300 ) >/dev/null 2>&1 &
  REPLY=$!; SPAWNED+=("$REPLY"); disown "$REPLY" 2>/dev/null
}
spawn_bun_as() {  # <dir> <args…>; sets REPLY to a `bun` whose command line ends with those arguments
  # After -c 'script', bash takes the rest as $0 $1…: they are in /proc/<pid>/cmdline
  # as given, which is all the bridge selectors read.
  local d="$1"; shift
  ( cd "$d" && exec "$BIN_BUSY/bun" -c 'sleep 300 & wait' "$@" ) >/dev/null 2>&1 &
  REPLY=$!; SPAWNED+=("$REPLY"); disown "$REPLY" 2>/dev/null
}
spawn_busy_bun() {  # <dir>; sets REPLY to a `bun` that HAS a `claude` child
  # `& wait` forces a real child: bash would otherwise exec the last command in
  # -c directly, replacing itself, and there would be no child to find.
  ( cd "$1" && exec "$BIN_BUSY/bun" -c "\"$BIN/claude\" 300 & wait" ) >/dev/null 2>&1 &
  REPLY=$!; SPAWNED+=("$REPLY"); disown "$REPLY" 2>/dev/null
}

echo "== own_pids: selects by owner AND directory =="
spawn_in "$DIR_A" claude; PID_A=$REPLY
spawn_in "$DIR_B" claude; PID_B=$REPLY
sleep 0.3
GOT_A=$(own_pids claude "$DIR_A" | tr '\n' ' ')
GOT_B=$(own_pids claude "$DIR_B" | tr '\n' ' ')
has   "finds my process in its own directory"        "$GOT_A" "$PID_A"
hasnt "does not select a process from another dir"   "$GOT_A" "$PID_B"
has   "finds the other one when asked for its dir"   "$GOT_B" "$PID_B"
hasnt "and that query excludes the first"            "$GOT_B" "$PID_A"

echo
echo "== the empty-argument guard: select nothing, never everything =="
is "empty dir selects nothing"          "$(own_pids claude '' | wc -l)" "0"
is "empty procname selects nothing"     "$(own_pids '' "$DIR_A" | wc -l)" "0"
is "both empty selects nothing"         "$(own_pids '' '' | wc -l)" "0"
not_ "busy with no dir is false"        busy ""

echo
echo "== owns_pid: unprovable ownership is never ownership =="
# pid 1 is root-owned and its cwd is unreadable to us — the exact shape of
# another user's bridge, which is what the old `comm`-based guard let through.
not_ "pid 1 (root, unreadable cwd) is not mine"  owns_pid 1 /
not_ "a nonexistent pid is not mine"             owns_pid 999999 "$DIR_A"
not_ "a pid with no dir argument is not mine"    owns_pid "$PID_A" ""
not_ "my pid in the WRONG dir is not mine"       owns_pid "$PID_A" "$DIR_B"
yes_ "my pid in the RIGHT dir is mine"           owns_pid "$PID_A" "$DIR_A"

echo
echo "== the regression this branch exists for: another user's bridge is untouchable =="
# On a multi-user box this exercises a REAL foreign bridge. apply.sh's old
# selector (pgrep -f + a /proc/<pid>/comm guard) selected exactly this process
# and called kill -TERM on it; as root that succeeds and takes down another
# person's bot mid-reply.
FOREIGN=""
for p in $(pgrep -x bun 2>/dev/null); do
  [ "$(stat -c %u "/proc/$p" 2>/dev/null)" = "$(id -u)" ] || { FOREIGN="$p"; break; }
done
if [ -n "$FOREIGN" ]; then
  echo "  (found a foreign bun on this box: pid $FOREIGN, owner $(stat -c %U "/proc/$FOREIGN" 2>/dev/null))"
  not_ "a foreign bun is not mine, even guessing my own dir" owns_pid "$FOREIGN" "$PWD"
  hasnt "and own_pids never lists it" "$(own_pids bun "$PWD" | tr '\n' ' ')" "$FOREIGN"
  # The old guard, reproduced: this is what used to pass.
  is "…while /proc/<pid>/comm — the OLD guard — still says 'bun'" \
     "$(cat "/proc/$FOREIGN/comm" 2>/dev/null)" "bun"
else
  echo "  (no foreign bun running; skipping the live cross-user case)"
fi

echo
echo "== busy: only counts a run belonging to us =="
spawn_busy_bun "$DIR_A"; BUSY_BUN=$REPLY
sleep 0.5
yes_ "a bun with a claude child in our dir is busy"     busy "$DIR_A"
not_ "the same run does not make another dir busy"      busy "$DIR_B"
spawn_in "$DIR_B" bun; IDLE_BUN=$REPLY
sleep 0.3
not_ "a bun with no claude child is not busy"           busy "$DIR_B"

echo
echo "== wait_for_idle: bounded, and reports the cap rather than hanging =="
START=$(date +%s)
if wait_for_idle "$DIR_A" 6; then
  no "a permanently busy dir must NOT report idle"
else
  ok "a permanently busy dir hits the cap and returns failure"
fi
ELAPSED=$(( $(date +%s) - START ))
if [ "$ELAPSED" -le 20 ]; then ok "…and it gave up in ${ELAPSED}s, near the 6s cap"
else no "cap not honoured — waited ${ELAPSED}s"; fi
if wait_for_idle "$DIR_B" 30; then ok "an idle dir returns success"
else no "an idle dir should report idle"; fi

echo
echo "== stop_own: signals only ours, and says what it declined =="
spawn_in "$DIR_A" bun; VICTIM=$REPLY
sleep 0.3
OUT=$(stop_own "$DIR_A" TERM 2>&1)
sleep 0.3
case "$OUT" in *"signalled TERM -> pid $VICTIM"*) ok "signalled our own bun" ;;
                *) no "did not signal our own bun — output: $OUT" ;; esac
# A pid we just signalled is already exiting, so owns_pid can no longer prove it
# was ours — without an explicit exclusion it gets re-reported as "not provably
# mine", naming the very process the line above says we killed.
case "$OUT" in *"skipped pid $VICTIM"*) no "a pid we signalled was ALSO reported as skipped" ;;
                *) ok "a signalled pid is not also reported as skipped" ;; esac
if kill -0 "$VICTIM" 2>/dev/null; then no "our bun should have been signalled"; else ok "our bun is gone"; fi
if [ -n "$FOREIGN" ]; then
  case "$OUT" in *"skipped pid $FOREIGN"*) ok "declined the foreign bun, and said so" ;;
                  *) no "did not report skipping the foreign bun" ;; esac
  # Liveness of a FOREIGN pid must be read from /proc, not `kill -0`: signal 0
  # to another user's process returns EPERM, which is a non-zero exit and looks
  # exactly like death. Getting this wrong reports a cross-user kill that never
  # happened — which is a bad way to find out your safety test is lying.
  if [ -d "/proc/$FOREIGN" ]; then ok "the foreign bun is still alive"
  else no "THE FOREIGN BUN WAS KILLED — this is the bug"; fi
fi

echo
echo "== bridge_pids: the bridge alone, among the buns of one folder =="
# The live server and a run's tools are buns of ours in the deployment's folder too.
# start.sh counted them as the bridge: "Already running", and it started nothing
# (2026-12-29: the bot stayed down until someone started it by hand).
spawn_bun_as "$DIR_A" run bridge.ts;           BRIDGE=$REPLY
spawn_bun_as "$DIR_A" "$DIR_A/bridge.ts";      BRIDGE_BY_PATH=$REPLY
spawn_bun_as "$DIR_A" run live/server.ts;      LIVE=$REPLY
spawn_bun_as "$DIR_A" "$DIR_A/tasks/mcp.ts";   TOOLS=$REPLY
spawn_bun_as "$DIR_A" run notbridge.ts;        DECOY=$REPLY
spawn_bun_as "$DIR_B" run bridge.ts;           ELSEWHERE=$REPLY
sleep 0.3
GOT=$(bridge_pids "$DIR_A" | tr '\n' ' ')
has   "the bridge is selected"                              "$GOT" "$BRIDGE"
has   "so is one started by its path"                       "$GOT" "$BRIDGE_BY_PATH"
hasnt "the live server is not the bridge"                   "$GOT" "$LIVE"
hasnt "a run's tools server is not the bridge"              "$GOT" "$TOOLS"
hasnt "a file whose name only ends in bridge.ts is not"     "$GOT" "$DECOY"
hasnt "a bridge in another folder is not ours"              "$GOT" "$ELSEWHERE"
has   "own_pids does list the live server (what start.sh went by)" "$(own_pids bun "$DIR_A" | tr '\n' ' ')" "$LIVE"
is    "empty dir selects nothing"                           "$(bridge_pids '' | wc -l)" "0"
not_  "an empty pid is not a bridge"                        is_bridge_pid ''
not_  "a pid that is gone is not a bridge"                  is_bridge_pid 99999999

echo
echo "== stop_bridges: the bridge is signalled, the live server and the tools are not =="
OUT=$(stop_bridges "$DIR_A" TERM 2>&1)
sleep 0.4
case "$OUT" in *"signalled TERM -> bridge pid $BRIDGE"*) ok "signalled the bridge, and said so" ;;
                *) no "did not signal the bridge — output: $OUT" ;; esac
if kill -0 "$BRIDGE" 2>/dev/null; then no "the bridge should be gone"; else ok "the bridge is gone"; fi
if kill -0 "$LIVE" 2>/dev/null; then ok "the live server is still running"; else no "the live server was stopped"; fi
if kill -0 "$TOOLS" 2>/dev/null; then ok "the run's tools server is still running"; else no "the tools server was stopped"; fi
if kill -0 "$ELSEWHERE" 2>/dev/null; then ok "the bridge in another folder is still running"; else no "another folder's bridge was stopped"; fi
not_ "with no bridge left it reports nothing signalled" stop_bridges "$DIR_A" TERM
kill -9 "$LIVE" "$TOOLS" "$DECOY" "$ELSEWHERE" "$BRIDGE_BY_PATH" 2>/dev/null

echo
echo "== start.sh: a live server in the folder is not the bridge 'Already running' =="
if command -v tmux >/dev/null 2>&1; then
  DEP="$TMP/dep"; mkdir -p "$DEP/live"
  cp start.sh lib.sh respawn.sh "$DEP/"; : > "$DEP/.env"
  spawn_bun_as "$DEP" run live/server.ts; DEP_LIVE=$REPLY
  sleep 0.3
  # The session's own `bun` is the sleep copy, which rejects "run" and exits: respawn.sh
  # then waits out its back-off, so the session stays up with no bridge in it.
  START_SESS="xesious-shelltest-start-$$"; TMUX_SESSIONS+=("$START_SESS")
  OUT=$(cd "$DEP" && PATH="$BIN:$PATH" CLAUDE_TG_SESSION="$START_SESS" bash ./start.sh 2>&1)
  case "$OUT" in *"Already running"*) no "start.sh took the live server for the bridge — output: $OUT" ;;
                  *) ok "with only the live server up, it does not say 'Already running'" ;; esac
  case "$OUT" in *"Started in tmux session '$START_SESS'"*) ok "it starts the bridge's session" ;;
                  *) no "it did not start the session — output: $OUT" ;; esac
  yes_ "the session exists" tmux has-session -t "$START_SESS"
  if kill -0 "$DEP_LIVE" 2>/dev/null; then ok "the live server was not stopped on the way"; else no "starting the bridge stopped the live server"; fi
  spawn_bun_as "$DEP" run bridge.ts; DEP_BRIDGE=$REPLY
  sleep 0.3
  OUT=$(cd "$DEP" && PATH="$BIN:$PATH" CLAUDE_TG_SESSION="$START_SESS" bash ./start.sh 2>&1)
  case "$OUT" in *"Already running in $DEP (pid $DEP_BRIDGE)."*) ok "with a bridge up it says so, naming the bridge's pid alone" ;;
                  *) no "wrong 'Already running' line — output: $OUT" ;; esac
  kill -9 "$DEP_LIVE" "$DEP_BRIDGE" 2>/dev/null
  tmux kill-session -t "$START_SESS" 2>/dev/null
else
  echo "  (tmux not installed — skipping the start.sh cases)"
fi

echo
echo "== log_verdict: a RECOVERED 409 is not a failure =="
LOGD="$TMP/logs"; mkdir -p "$LOGD"
printf '[ok] polling Telegram\n' > "$LOGD/good.log"
printf 'starting up\n'           > "$LOGD/nopoll.log"
printf '[ok] polling Telegram\n[fatal] boom\n' > "$LOGD/fatal.log"
# The bridge catches a polling 409, waits ~40s and resumes — this is the shape of
# a HEALTHY startup, and the old check rolled it back for containing '409'.
printf '[warn] 409 conflict — waiting 40s\n[ok] polling Telegram (resumed #2)\n' > "$LOGD/recovered.log"
# Genuinely bad: nothing polled after the conflict.
printf '[ok] polling Telegram\n[warn] 409 conflict\n' > "$LOGD/stuck.log"

yes_ "a log that reached 'polling Telegram' is healthy"      log_verdict "$LOGD/good.log"
not_ "a log that never polled is not healthy"                log_verdict "$LOGD/nopoll.log"
not_ "a log with [fatal] is not healthy"                     log_verdict "$LOGD/fatal.log"
not_ "a missing log file is not healthy"                     log_verdict "$LOGD/nope.log"
not_ "no log argument at all is not healthy"                 log_verdict ""
yes_ "409 FOLLOWED by a successful poll is healthy"          log_verdict "$LOGD/recovered.log"
not_ "409 with no poll after it is not healthy"              log_verdict "$LOGD/stuck.log"
case "$(log_verdict "$LOGD/stuck.log" 2>&1)" in
  *"409 conflict"*) ok "…and it says which check failed" ;;
  *) no "no reason given for the 409 failure" ;;
esac

echo
echo "== snapshot_tree / restore_tree: rollback covers EVERY tracked file =="
# The regression: rollback used to restore bridge.ts alone. lib.ts is now
# load-bearing (stream parser, renderers, rich-message routing), so a bad edit
# there survived the rollback and the bot came back still broken.
REPO="$TMP/repo"; mkdir -p "$REPO"
cd "$REPO"
git init -q . 2>/dev/null
printf 'ORIGINAL bridge\n' > bridge.ts
printf 'ORIGINAL lib\n'    > lib.ts
printf 'ORIGINAL libsh\n'  > lib.sh
mkdir -p live && printf 'ORIGINAL server\n' > live/server.ts
git add -A 2>/dev/null
BAKD="$TMP/bak"; mkdir -p "$BAKD"
yes_ "snapshot_tree succeeds in a git checkout" snapshot_tree "$BAKD"
is "…and it captured all four tracked files" "$(tar -tf "$BAKD/tree.tar" 2>/dev/null | wc -l)" "4"

printf 'BROKEN\n' > bridge.ts
printf 'BROKEN\n' > lib.ts
printf 'BROKEN\n' > live/server.ts
restore_tree "$BAKD"
is "bridge.ts restored"      "$(cat bridge.ts)"      "ORIGINAL bridge"
is "lib.ts restored TOO"     "$(cat lib.ts)"         "ORIGINAL lib"
is "live/server.ts restored" "$(cat live/server.ts)" "ORIGINAL server"

# Uncommitted edits are the reason this is a file snapshot rather than a git
# checkout: they must survive the round trip, and `git reset --hard` would eat them.
printf 'UNCOMMITTED WORK\n' >> lib.ts
BAKD2="$TMP/bak2"; mkdir -p "$BAKD2"
snapshot_tree "$BAKD2"
printf 'BROKEN\n' > lib.ts
restore_tree "$BAKD2"
case "$(cat lib.ts)" in *"UNCOMMITTED WORK"*) ok "uncommitted edits survive snapshot+restore" ;;
                        *) no "uncommitted edits were lost" ;; esac

not_ "snapshot_tree with no destination fails"  snapshot_tree ""
not_ "restore_tree with no snapshot fails"      restore_tree "$TMP/nonexistent"
cd "$ROOT"

echo
echo "== session_name_for: unique per directory, tmux-safe =="
N1="$(session_name_for /srv/xesious)"
N2="$(session_name_for /opt/other/xesious)"      # SAME basename, different path
N3="$(session_name_for /opt/bridge-two)"
case "$N1" in claude-tg-xesious-*) ok "keeps the basename, readable" ;;
              *) no "unexpected shape: $N1" ;; esac
# The regression: basename alone collided, and tmux refuses a duplicate session
# name, so the second deployment could not start.
if [ "$N1" = "$N2" ]; then no "two dirs sharing a basename still collide ($N1)"
else ok "two dirs sharing a basename get different names"; fi
if [ "$N1" = "$N3" ]; then no "different dirs collided"; else ok "different basenames differ too"; fi
is "deterministic for the same path" "$(session_name_for /srv/xesious)" "$N1"
is "':' and '.' are reduced (tmux treats them specially)" \
   "$(session_name_for '/tmp/we.ird:name' | sed 's/-[0-9a-f]*$//')" "claude-tg-we-ird-name"
for n in "$N1" "$N2" "$N3"; do
  case "$n" in *:*|*.*) no "derived name '$n' contains a tmux metacharacter" ;;
                *) ok "'$n' has no tmux metacharacter" ;; esac
done

echo
echo "== tmux_own_sessions: three proofs, and it spares a decoy in the SAME dir =="
if ! command -v tmux >/dev/null 2>&1; then
  echo "  (tmux not installed; skipping)"
else
  DIR_T="$TMP/tmuxtest"; mkdir -p "$DIR_T"
  S_MINE="xesious-t0-bridge-$$"; S_DECOY="xesious-t0-decoy-$$"
  # Ours: a wrapper whose command line mentions bridge.ts, like start.sh's. It has
  # to be a LOOP, not a bare `sleep`: `bash -c 'sleep 300'` execs into sleep and
  # replaces itself, so the pane's cmdline loses the bridge.ts marker entirely and
  # the session stops looking like ours. start.sh's real wrapper is a while-loop
  # for its own reasons, which is why production does not hit this.
  tmux new-session -d -s "$S_MINE" -c "$DIR_T" "bash -c 'while true; do sleep 5; done  # bun run bridge.ts'" 2>/dev/null
  TMUX_SESSIONS+=("$S_MINE")
  # The decoy reproduces the real hazard on this box: same owner, SAME directory,
  # but it is an operator shell, not a bridge. A cwd match would kill it.
  tmux new-session -d -s "$S_DECOY" -c "$DIR_T" "bash -c 'while true; do sleep 5; done'" 2>/dev/null
  TMUX_SESSIONS+=("$S_DECOY")
  sleep 1

  MINE="$(tmux_own_sessions "$DIR_T" | tr '\n' ' ')"
  has   "finds the session running our bridge"        "$MINE" "$S_MINE"
  hasnt "does NOT claim the decoy in the same dir"    "$MINE" "$S_DECOY"
  hasnt "does not claim the real production session"  "$MINE" "claude-tg"

  OUT="$(tmux_kill_own "$DIR_T" 2>&1)"
  sleep 1
  case "$OUT" in *"killed session '$S_MINE'"*) ok "killed our session" ;;
                  *) no "did not kill our session — output: $OUT" ;; esac
  case "$OUT" in *"skipped session '$S_DECOY'"*) ok "reported sparing the decoy" ;;
                  *) no "did not report sparing the decoy" ;; esac
  if tmux has-session -t "$S_DECOY" 2>/dev/null; then ok "THE DECOY SURVIVED (this is the fix)"
  else no "the decoy was killed — a cwd-only match would do this"; fi
  if tmux has-session -t "$S_MINE" 2>/dev/null; then no "our session should be gone"
  else ok "our session is gone"; fi

  # A directory with no bridge of ours must produce no kills at all.
  OUT2="$(tmux_kill_own "$TMP/empty-dir" 2>&1)"
  case "$OUT2" in *"no session is running a bridge of ours"*) ok "an unknown dir kills nothing, and says so" ;;
                   *) no "unexpected output for an unknown dir: $OUT2" ;; esac
  not_ "tmux_own_sessions with no dir returns nothing" test -n "$(tmux_own_sessions '')"
fi

echo
echo "== respawn.sh: distinguishes a clean exit from a crash =="
# The bug this pins: the old inline loop was `bun run bridge.ts 2>&1 | tee -a
# bridge.log`, so $? was TEE's status. Every exit looked identical and every
# restart — including a deliberate one — paid the full 50s back-off.
run_respawn() {  # <exit-code> ; sets REPLY to the log contents
  local rc="$1"
  local d="$TMP/respawn-$rc"
  mkdir -p "$d/bin"
  cp "$ROOT/respawn.sh" "$d/"
  printf '#!/bin/sh\nexit %s\n' "$rc" > "$d/bin/bun"; chmod +x "$d/bin/bun"
  ( cd "$d" && PATH="$d/bin:$PATH" TG_RESPAWN_BACKOFF=1 \
      TG_RESPAWN_HELD_BACKOFF="${TG_RESPAWN_HELD_BACKOFF:-1}" exec bash ./respawn.sh ) >/dev/null 2>&1 &
  local pid=$!; SPAWNED+=("$pid"); disown "$pid" 2>/dev/null
  sleep 2
  kill -9 "$pid" 2>/dev/null
  pkill -9 -P "$pid" 2>/dev/null
  REPLY="$(cat "$d/bridge.log" 2>/dev/null)"
}

run_respawn 0; LOG_CLEAN="$REPLY"
case "$LOG_CLEAN" in *"clean exit"*) ok "exit 0 is reported as a clean exit" ;;
                      *) no "exit 0 not recognised — log: $LOG_CLEAN" ;; esac
case "$LOG_CLEAN" in *"restarting now"*) ok "…and it restarts immediately, no back-off" ;;
                      *) no "clean exit did not restart immediately" ;; esac
case "$LOG_CLEAN" in *"restarting in"*) no "a clean exit must not wait out the 409 back-off" ;;
                      *) ok "a clean exit never waits out the back-off" ;; esac

# NB: not exit 3 — that code is reserved for "another instance holds the token"
# and is handled separately below. Using it here made this case assert the wrong
# branch, which the deploy gate caught before it reached production.
run_respawn 4; LOG_CRASH="$REPLY"
case "$LOG_CRASH" in *"rc=4"*) ok "a crash reports the bridge's real exit code" ;;
                      *) no "exit code not propagated (PIPESTATUS) — log: $LOG_CRASH" ;; esac
case "$LOG_CRASH" in *"restarting in 1s"*) ok "…and it does back off before retrying" ;;
                      *) no "a crash did not back off" ;; esac

# Exit 3 means another instance holds the bot token. Retrying is right — it clears
# when that instance stops — but at the crash cadence it would reprint the same
# fatal lines every 50s and bury the log, so it gets its own long back-off.
TG_RESPAWN_HELD_BACKOFF=1 run_respawn 3; LOG_HELD="$REPLY"
case "$LOG_HELD" in *"holds this bot token"*) ok "exit 3 is recognised as a token conflict" ;;
                     *) no "exit 3 not handled — log: $LOG_HELD" ;; esac
case "$LOG_HELD" in *"rc=3"*) no "a token conflict must not be reported as a generic crash" ;;
                     *) ok "…and not reported as a generic crash" ;; esac

echo
echo "== tmux_own_sessions recognises the respawn.sh wrapper too =="
if command -v tmux >/dev/null 2>&1; then
  DIR_R="$TMP/respawn-session"; mkdir -p "$DIR_R"
  S_R="xesious-t0-respawn-$$"
  tmux new-session -d -s "$S_R" -c "$DIR_R" "bash -c 'while true; do sleep 5; done  # bash /x/respawn.sh'" 2>/dev/null
  TMUX_SESSIONS+=("$S_R")
  sleep 1
  has "a session running respawn.sh is ours" "$(tmux_own_sessions "$DIR_R" | tr '\n' ' ')" "$S_R"
  tmux kill-session -t "$S_R" 2>/dev/null
fi

echo
echo "== voice/setup.sh installs without root, and never aborts on an optional step =="
# The reported bug: the script opened by apt-installing ffmpeg under `set -e`, so a
# box with no sudo died on line one and installed NOTHING — not faster-whisper, not
# Kokoro, neither of which needs a system package. "Switch to root" was the only way
# through, and on a VPS that is a different account with a different pip prefix.
VS="$ROOT/voice/setup.sh"

# A PATH with no ffmpeg, no sudo, and an apt-get that fails the way an unprivileged
# box fails: this is the exact shape that used to abort at step 1.
VBIN="$TMP/vbin"; mkdir -p "$VBIN"
for b in bash sh env cat echo mktemp rm mv ln mkdir dirname pwd id curl printf grep sed head tail cut python3 timeout; do
  p="$(command -v "$b" 2>/dev/null)" && ln -sf "$p" "$VBIN/$b"
done
printf '#!/bin/sh\necho "E: Could not open lock file (13: Permission denied)" >&2\nexit 100\n' > "$VBIN/apt-get"
chmod +x "$VBIN/apt-get"

bash -n "$VS" && ok "setup.sh parses" || no "setup.sh has a syntax error"
bash -n "$ROOT/voice/tts.sh" && ok "tts.sh parses" || no "tts.sh has a syntax error"

# `set -e` must NOT be in force: one optional failure aborting the required steps is
# the entire bug. Asserted on the source, because the behaviour it causes is exactly
# what this box can no longer reproduce now that ffmpeg is installed.
if grep -qE '^set -[a-z]*e' "$VS"; then
  no "setup.sh still uses 'set -e' — one optional failure will abort the whole install"
else
  ok "setup.sh does not abort on the first failing step"
fi

# The pip entry point. `pip3` is a PATH-resolved console script that may belong to a
# different interpreter, and it commonly lives in ~/.local/bin, which sudo drops —
# so "switch to root" is what REMOVES pip. `python3 -m pip` is the same interpreter
# by construction.
if grep -qE '(^|[^-])\bpip3 install' "$VS"; then
  no "setup.sh still installs via the pip3 console script"
else
  ok "setup.sh installs with python3 -m pip, not the pip3 script"
fi

# --break-system-packages must never be used WITHOUT --user: that aims the retry at
# system site-packages, which as root damages the distro's Python.
if grep -q 'break-system-packages' "$VS" && ! grep -q 'PIP_ARGS\[@\]}" --break-system-packages' "$VS"; then
  no "--break-system-packages is used without preserving --user"
else
  ok "--break-system-packages keeps --user, so nothing is written system-wide"
fi

# --check must report honestly and change nothing.
# grep, not has(): has() requires the needle to be space-delimited and these are
# line-initial labels.
CHECK_OUT="$(cd "$ROOT" && env PATH="$VBIN" HOME="$HOME" bash "$VS" --check 2>&1)"
echo "$CHECK_OUT" | grep -qE '^ffmpeg +: MISSING' \
  && ok "--check reports the ffmpeg it cannot find" \
  || no "--check did not report the missing ffmpeg — got: $CHECK_OUT"
# The two halves fail independently — a missing ffmpeg breaks only OUTBOUND voice —
# so a check that collapsed them into one verdict would send you hunting the wrong one.
echo "$CHECK_OUT" | grep -q 'faster-whisper (STT)' \
  && echo "$CHECK_OUT" | grep -q 'kokoro-onnx    (TTS)' \
  && ok "--check reports listening and speaking separately" \
  || no "--check does not separate STT from TTS — got: $CHECK_OUT"
# It must change nothing.
echo "$CHECK_OUT" | grep -q 'installing' \
  && no "--check installed something instead of only reporting" \
  || ok "--check changes nothing"

# An unknown flag warns instead of aborting — the old script silently ignored a
# second flag and `set -e` made any surprise fatal.
BOGUS="$(cd "$ROOT" && bash "$VS" --bogus --check 2>&1)"
has "an unknown flag warns rather than aborting" "$BOGUS" "unknown option --bogus"

# tts.sh must RESOLVE ffmpeg rather than assume it, and say so when it cannot —
# a bare 127 reached the user as silence.
if grep -q 'TG_FFMPEG' "$ROOT/voice/tts.sh"; then
  ok "tts.sh resolves ffmpeg through an override and a private copy"
else
  no "tts.sh still calls ffmpeg unconditionally"
fi
NOFF="$(cd "$ROOT" && echo hi | env PATH="$VBIN" HOME="$HOME" bash "$ROOT/voice/tts.sh" "$TMP/x.ogg" 2>&1; true)"
has "tts.sh names the missing ffmpeg instead of failing blank" "$NOFF" "no ffmpeg"

echo
echo "== context/setup.sh picks the plain llama.cpp build and changes nothing on --check =="
CS="$ROOT/context/setup.sh"
contains() { case "$2" in *"$3"*) ok "$1" ;; *) no "$1 — '$3' not in '$2'" ;; esac; }
bash -n "$CS" && ok "context/setup.sh parses" || no "context/setup.sh has a syntax error"
CDATA="$TMP/xdata"; mkdir -p "$CDATA"
CHK="$(XESIOUS_DATA="$CDATA" TG_CONTEXT_ENGINES="$TMP/ce.json" CACHE_PORT=1 bash "$CS" --check 2>&1)"
contains "--check reports a missing llama-server" "$CHK" "llama-server: not installed"
[ -z "$(ls -A "$CDATA")" ] && [ ! -e "$TMP/ce.json" ] && ok "--check wrote nothing" || no "--check changed files"
# A curl that answers the release lookup with GPU builds listed first, then fails the
# download: the script must have chosen the CPU build for this machine.
CBIN="$TMP/cbin"; mkdir -p "$CBIN"
case "$(uname -m)" in aarch64|arm64) CARCH=arm64 ;; *) CARCH=x64 ;; esac
cat > "$CBIN/curl" <<CURL
#!/bin/sh
case "\$*" in *api.github.com*) cat <<'J'
{ "assets": [
  { "browser_download_url": "https://example.test/llama-b9999-bin-ubuntu-vulkan-$CARCH.tar.gz" },
  { "browser_download_url": "https://example.test/llama-b9999-bin-ubuntu-$CARCH.tar.gz" },
  { "browser_download_url": "https://example.test/llama-b9999-bin-win-cpu-x64.zip" } ] }
J
;; *) exit 22 ;; esac
CURL
chmod +x "$CBIN/curl"
PICK="$(PATH="$CBIN:$PATH" XESIOUS_DATA="$CDATA" TG_CONTEXT_ENGINES="$TMP/ce.json" bash "$CS" 2>&1; true)"
contains "setup.sh downloads the CPU build, not the Vulkan one" "$PICK" "downloading https://example.test/llama-b9999-bin-ubuntu-$CARCH.tar.gz"
contains "a failed download stops the setup" "$PICK" "download failed"

echo
echo "== browser/view.sh: what it does not understand is refused before anything is started =="
VIEW="$PWD/browser/view.sh"
OUT="$(bash "$VIEW" on tomorrow 2>&1; echo "rc=$?")"
contains "a word that is no option is refused" "$OUT" "not understood: tomorrow"
contains "…with a failing status" "$OUT" "rc=1"
OUT="$(bash "$VIEW" on 500 2>&1; echo "rc=$?")"
contains "more minutes than a view may last is refused" "$OUT" "minutes: 1 to 120"
OUT="$(bash "$VIEW" on 0 2>&1; echo "rc=$?")"
contains "so is none" "$OUT" "minutes: 1 to 120"
OUT="$(bash "$VIEW" on 'ftp://example.com/x' 2>&1; echo "rc=$?")"
contains "an address that is not http(s) is refused" "$OUT" "not understood: ftp://example.com/x"
OUT="$(bash "$VIEW" 2>&1; echo "rc=$?")"
contains "with no command it says how it is used" "$OUT" "browser/view.sh on [minutes] [phone|desktop] [url]"
contains "…and fails" "$OUT" "rc=2"

echo
echo "-- $PASS passed, $FAIL failed --"
[ "$FAIL" -eq 0 ]
