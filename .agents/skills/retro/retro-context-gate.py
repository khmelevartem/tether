#!/usr/bin/env python3
"""Check the current thread even when the retrospective targets an older one."""
import argparse
from pathlib import Path
import sys

sys.dont_write_bytecode = True
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))
from codex_sessions import latest_context, transcript

parser = argparse.ArgumentParser()
parser.add_argument("--threshold", type=int, default=60_000)
args = parser.parse_args()
try:
    context = latest_context(transcript())
except (OSError, ValueError, KeyError, TypeError):
    context = None
if not context:
    print("UNKNOWN — no current context measurement. Use the transcript and commit history.")
elif context[0] > args.threshold:
    print(f"ABORT — current context {context[0]:,} exceeds {args.threshold:,}. "
          "Compact or start a fresh session before running $retro.")
    sys.exit(3)
else:
    print(f"PASS — current context {context[0]:,} ≤ {args.threshold:,}.")
