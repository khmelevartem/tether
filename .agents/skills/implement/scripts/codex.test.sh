#!/usr/bin/env bash
# Exercise the workflow in a throwaway repo without GitHub or user sessions.
set -euo pipefail
root=$(cd "$(dirname "$0")/../../../.." && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
export CODEX_HOME="$tmp/home" CODEX_THREAD_ID=test-id PATH="$tmp:$PATH"
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE TETHER_SKIP_WORKTREE_HOOK
cat > gh <<'EOF'
#!/bin/sh
case "$1" in
  issue) echo "Sample task" ;;
  pr) case "$*" in
        *--head*) echo "[]" ;;
        *) echo "$PR_LIST" ;;
      esac ;;
esac
EOF
chmod +x gh
git init -q -b main
git config user.name test
git config user.email test@example.org
git config commit.gpgsign false
git config core.hooksPath /dev/null
git commit -qm base --allow-empty
git update-ref refs/remotes/origin/main HEAD
git worktree add -q --detach "linked checkout"
scripts="$root/.agents/skills/implement/scripts"
guard="$root/.codex/hooks/worktree.py"
mkdir -p .codex/worktrees/stray
if (cd .codex/worktrees/stray && python3 "$guard" --check 2>/dev/null); then exit 1; fi

cd "linked checkout"
bash "$scripts/ensure-branch.sh" 42
bash "$scripts/ensure-branch.sh" 42
[ "$(bash "$root/.agents/skills/choose-issue/scripts/branch-signal.sh" 42)" = codex/42-sample-task ]
mkdir .codex
touch .codex/hooks.json
git add .codex/hooks.json
git commit -qm change
export PR_LIST='[{"number":99,"title":"#42: previous attempt"}]'
status=0
bash "$scripts/classify-state.sh" >state 2>/dev/null || status=$?
[ "$status" = 3 ]
grep -qx 'checkout_pr=99' state
export PR_LIST='[]'
state=$(bash "$scripts/classify-state.sh")
grep -qx 'issue=42' <<<"$state"
grep -qx 'touched=codex' <<<"$state"
bash "$scripts/select-reviewers.sh" docs infra codex | grep 'review-consistency' >/dev/null

python3 - "$guard" <<'PY'
import json, os, subprocess, sys
def check(patch):
    data = {"cwd": os.getcwd(), "tool_name": "apply_patch", "tool_input": {"command": patch}}
    result = subprocess.check_output([sys.executable, sys.argv[1]], input=json.dumps(data), text=True)
    return json.loads(result)["hookSpecificOutput"]["permissionDecision"] if result else None

assert not check("*** Add File: own file")
assert check("*** Update File: own file\n*** Move to: ../foreign") == "deny"
assert check("*** Add File: own\n*** Delete File: ../foreign") == "deny"
PY

mkdir -p "$CODEX_HOME/sessions/2026/01/01"
file="$CODEX_HOME/sessions/2026/01/01/rollout-date-test-id.jsonl"
cat > "$file" <<'EOF'
{"type":"session_meta","payload":{"id":"test-id"}}
{"type":"event_msg","payload":{"type":"token_count","info":{"last_token_usage":{"input_tokens":80000},"total_token_usage":{"input_tokens":80000,"output_tokens":20,"total_tokens":80020},"model_context_window":100000}}}
EOF
event=$(printf '{"transcript_path":"%s","session_id":"fixture"}' "$file")
guard="$root/.codex/hooks/orchestrator-context-guard.py"
export TMPDIR="$tmp"
python3 -B "$guard" <<<"$event" | grep -q '80%'
[ -z "$(python3 -B "$guard" <<<"$event")" ]
gate="$root/.agents/skills/retro/retro-context-gate.py"
status=0
python3 "$gate" >/dev/null || status=$?
[ "$status" = 3 ]
echo '{"type":"event_msg","payload":{"type":"token_count","info":{"last_token_usage":{"input_tokens":3000},"total_token_usage":{"input_tokens":83000,"output_tokens":40,"total_tokens":83040}}}}' >> "$file"
python3 "$gate" | grep -q PASS
python3 "$root/.agents/scripts/codex_sessions.py" | grep -q 'input=83,000'
