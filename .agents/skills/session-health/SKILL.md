---
name: session-health
description: Report token usage, caching and context pressure for a Codex session or the Tether session history.
---

Run `python3 .agents/scripts/codex_sessions.py` from the repository root. Add `--session <path.jsonl>` for a specific rollout or `--all` for project history. For `corpus`, compare the current peak to the median and p90.

Summarize in 3–5 lines. Report input, cached input, output, context pressure and direct subagent share when available. Cached input is part of input. The live guard warns at 75% and 90% of the reported context window. Treat missing data as unknown. Token counts alone do not establish a bill.
