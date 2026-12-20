#!/usr/bin/env python3
"""Warn once per escalation in the current Codex context window."""
import json
from pathlib import Path
import sys
import tempfile
from hashlib import sha256

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / ".agents/scripts"))
from codex_sessions import latest_context


def main():
    event = json.load(sys.stdin)
    context = latest_context(event.get("transcript_path"))
    if not context:
        return
    used, window = context
    if not window:
        return
    level = int(used >= window * 0.75) + int(used >= window * 0.90)
    key = sha256(event["session_id"].encode()).hexdigest()
    state = Path(tempfile.gettempdir()) / ("tether-guard-" + key)
    previous = int(state.read_text()) if state.exists() else 0
    if level == previous:
        return
    state.write_text(str(level))
    if level > previous:
        action = "Compact before continuing." if level == 2 else "Keep only summaries and gate decisions."
        message = f"Context at {used/window:.0%} ({used:,} of {window:,} tokens). {action}"
        print(json.dumps({"systemMessage": message, "hookSpecificOutput": {
            "hookEventName": "PostToolUse", "additionalContext": message,
        }}))


if __name__ == "__main__":
    try:
        main()
    except (OSError, KeyError, ValueError, TypeError):
        pass
