#!/usr/bin/env bash
# Shared environment for smoke-test blocks. Source at the top of every block:
#   . "$(dirname "${BASH_SOURCE[0]}")/smoke-env.sh"
#
# Blocks run in separate shells and coordinate only through fixed filesystem paths, so each
# block re-derives identical, worktree-scoped values from here. The scoping keeps two smoke
# runs in different worktrees from sharing /tmp paths, PID bookkeeping, or kill scope.

TETHER_ROOT="$(git rev-parse --show-toplevel)"

# Stable per-worktree id (same path → same id across blocks; different worktree → different id).
SMOKE_ID="$(printf '%s' "$TETHER_ROOT" | cksum | cut -d' ' -f1)"
SMOKE_DIR="/tmp/smoke-$SMOKE_ID"
mkdir -p "$SMOKE_DIR"

SMOKE_JAR="${JAR:-$(ls "$TETHER_ROOT"/composeApp/build/libs/tether-cli-*.jar \
  "$TETHER_ROOT"/composeApp/build/libs/tether-cli.jar 2>/dev/null | head -1 || true)}"
JAR="$SMOKE_JAR"

# Desktop UI JVM's worktree-unique classpath entry — not tracked by PID lineage (see block-1),
# so both its startup poll and block-8's backstop kill scope by this jar path instead.
UI_JAR="$TETHER_ROOT/composeApp/build/libs/composeApp-desktop.jar"

UI_LOG="$SMOKE_DIR/desktop-ui.log"; PID_UI="$SMOKE_DIR/desktop-ui.pid"
FIFO_A="$SMOKE_DIR/cliA-in"; LOG_A="$SMOKE_DIR/cliA.log"; PID_A="$SMOKE_DIR/cliA.pid"; KEEPER_A="$SMOKE_DIR/cliA-keeper.pid"
FIFO_B="$SMOKE_DIR/cliB-in"; LOG_B="$SMOKE_DIR/cliB.log"; PID_B="$SMOKE_DIR/cliB.pid"; KEEPER_B="$SMOKE_DIR/cliB-keeper.pid"
FIFO_C="$SMOKE_DIR/cliC-in"; LOG_C="$SMOKE_DIR/cliC.log"; PID_C="$SMOKE_DIR/cliC.pid"; KEEPER_C="$SMOKE_DIR/cliC-keeper.pid"
# CLI A's real exit code, written by its launch wrapper (block-2); block-7 reads this instead of
# `wait` on a disowned PID, which returns 127 from another shell.
EXIT_A="$SMOKE_DIR/cliA.exit"
# Persisted-identity config dir for CLI B — restart-stable fingerprint so block-3.3 retry resumes.
CONFIG_DIR_B="$SMOKE_DIR/cliB-config"
IOS_BUILD_LOG="$SMOKE_DIR/ios-build.log"
IOS_LAUNCH_LOG="$SMOKE_DIR/ios-launch.log"
IOS_UDID_FILE="$SMOKE_DIR/ios.udid"

# Basename prefix for files this run sends — lets receiver-dir cleanup target exactly this run.
SMOKE_SEND_PREFIX="smoke-$SMOKE_ID"
DOWNLOADS_B="${DOWNLOADS_B:-$HOME/Downloads/Tether}"

smoke_android_receipt() {
  local serial="$1" source="$2" name="${2##*/}" path quoted
  [[ "$name" =~ ^${SMOKE_SEND_PREFIX}-android-[a-f0-9]{24}\.txt$ ]] || return 1
  path=$(adb -s "$serial" shell "find /sdcard/ -type f -name '$name' 2>/dev/null" || true)
  [[ "$path" == /sdcard/*/"$name" && "$path" != *$'\n'* ]] || return 1
  quoted=$(python3 -c 'import shlex,sys; print(shlex.quote(sys.argv[1]))' "$path") || return 1
  adb -s "$serial" exec-out "cat $quoted" | cmp -s - "$source" || return 1
  if [ "${3:-}" = cleanup ]; then
    adb -s "$serial" shell "rm $quoted"
  fi
}

smoke_check_receipt() {
  local expected actual file i
  expected=$(
    echo "[receive] start — $# from SmokeMacA"
    for file in "$@"; do echo "[receive] ${file##*/}  done from SmokeMacA"; done
    echo "[receive] done — $#/$# received from SmokeMacA"
  )
  for i in 1 2 3; do
    actual=$(grep '^\[receive\]' "$LOG_B" | tail -n "$(( $# + 2 ))" || true)
    if [ "$actual" = "$expected" ]; then
      echo "PASS: CLI B reported $#/$# received from SmokeMacA"
      return
    fi
    sleep 1
  done
  echo "FAIL: unexpected CLI B receipt — $actual"
}

# Kill every smoke CLI java process launched from THIS worktree's jar, plus the FIFO keepers.
# Scoped to the worktree jar path, so a concurrent run in another worktree is left untouched.
smoke_kill_instances() {
  [ -n "$SMOKE_JAR" ] && pkill -9 -f "$SMOKE_JAR" 2>/dev/null
  for f in "$KEEPER_A" "$KEEPER_B" "$KEEPER_C"; do
    [ -f "$f" ] && kill -9 "$(cat "$f")" 2>/dev/null
  done
  return 0
}

smoke_instances_alive() {
  [ -n "$SMOKE_JAR" ] && pgrep -f "$SMOKE_JAR" >/dev/null 2>&1
}

# Kills a process and every descendant, leaves first — for a process with a live child tree
# where killing only the top PID would orphan its children.
smoke_kill_tree() {
  local pid="$1" children
  children=$(pgrep -P "$pid" 2>/dev/null || true)
  for c in $children; do smoke_kill_tree "$c"; done
  kill -9 "$pid" 2>/dev/null || true
}

# Guarantees $SMOKE_DIR and all processes holding files under it are gone, scoped to this worktree.
smoke_reset() {
  if [ -d "$SMOKE_DIR" ]; then
    local holders
    holders=$(lsof -t +D "$SMOKE_DIR" 2>/dev/null | grep -v "^$$\$" || true)
    [ -n "$holders" ] && kill -9 $holders 2>/dev/null
  fi
  smoke_kill_instances
  rm -rf "$SMOKE_DIR" 2>/dev/null
  return 0
}
