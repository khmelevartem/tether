# Codex worktrees and sessions

Use one Git checkout per concurrent issue. `$implement` creates `codex/<issue>-<slug>` from the current HEAD on main or a detached Codex worktree. Start from the intended base. Keep the checkout path stable while the session is active. [Issue selection](../../.agents/skills/choose-issue/scripts/branch-signal.sh) checks branch names and commit subjects.

The session start hook copies missing `local.properties` from the main checkout. The [worktree guard](../../.codex/hooks/worktree.py) checks Git registration before shell commands and patches, including patch move destinations. A nested directory without a registered checkout can resolve to its parent. Inspect `git worktree list` and reopen the correct checkout. For a deliberate cross-worktree operation the hook process accepts `TETHER_SKIP_WORKTREE_HOOK=1`. Shell command contents remain subject to Codex permissions.

The [stop hook](../../.agents/scripts/cleanup-worktrees.sh) only removes clean, inactive linked checkouts under `.codex/worktrees/` on numbered Codex branches when the remote branch is gone and the exact head has a merged PR.

For `$retro` and `$session-health`, [session lookup](../../.agents/scripts/codex_sessions.py) uses `CODEX_THREAD_ID` and local JSONL rollouts under `CODEX_HOME` (default `~/.codex`). A separate retro thread can target the original thread with `TETHER_RETRO_THREAD_ID`. Missing logs leave Git and PR history as evidence.
