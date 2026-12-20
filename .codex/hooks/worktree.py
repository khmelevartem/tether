#!/usr/bin/env python3
"""Check Git registration and Codex patch destinations."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys


def git(cwd, *args):
    return subprocess.check_output(
        ["git", "-C", str(cwd), *args], text=True, timeout=5
    ).rstrip("\n")


def check(cwd, patch=""):
    cwd = Path(cwd).resolve()
    root = Path(git(cwd, "rev-parse", "--show-toplevel")).resolve()
    roots = [Path(row[9:]).resolve()
             for row in git(cwd, "worktree", "list", "--porcelain", "-z").split("\0")
             if row.startswith("worktree ")]
    if root not in roots or any(marker in "/" + cwd.relative_to(root).as_posix() + "/"
                                for marker in ("/.codex/worktrees/", "/.claude/worktrees/")):
        return f"Unregistered worktree at {cwd}. Reopen a registered checkout before continuing."

    for name in re.findall(r"^\*\*\* (?:Add File|Update File|Delete File|Move to): (.+)$", patch, re.M):
        path = (cwd / name.strip()).resolve()
        owner = max((r for r in roots if r == path or r in path.parents),
                    key=lambda r: len(r.parts), default=None)
        if owner and owner != root:
            return f"Blocked patch to {path} in another worktree. Edit inside {root}."
    return None


if __name__ == "__main__":
    if "--check" in sys.argv:
        error = check(Path.cwd())
        if error:
            sys.exit(error)
    elif os.getenv("TETHER_SKIP_WORKTREE_HOOK") != "1":
        event = json.load(sys.stdin)
        patch = event["tool_input"]["command"] if event["tool_name"] == "apply_patch" else ""
        try:
            error = check(event["cwd"], patch)
        except (OSError, ValueError, subprocess.SubprocessError) as exc:
            error = f"Cannot verify the active worktree: {exc}"
        if error:
            print(json.dumps({"hookSpecificOutput": {
                "hookEventName": "PreToolUse", "permissionDecision": "deny",
                "permissionDecisionReason": error,
            }}))
