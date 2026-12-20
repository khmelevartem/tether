# Tether workflows in Codex

Open the repository as a trusted project in a new session. Review the [hooks](../.codex/hooks.json) with `/hooks` in Codex CLI. New or changed hooks wait for trust before running.

- [Skills](skills/) live in `.agents/skills/<name>/SKILL.md`. Invoke them with `$` or describe the task. Try `$choose-issue` for a read-only sprint overview.
- [Custom agents](../.codex/agents/) inherit the session model and permissions. Each TOML file sets the role, instructions and reasoning effort.
- [Worktree setup and cleanup](../docs/knowledge/codex-worktrees.md) use the active Git checkout.
- Run `./gradlew skillTests -q` to check workflows without building the app.

## Tone for prompt prose

[AGENTS.md §Code style](../AGENTS.md#code-style) and [`docs/engineering/long-lived-artifacts.md`](../docs/engineering/long-lived-artifacts.md) apply. Match siblings in the same folder.

Keep step prose a minimal directive checklist, not a tutorial. When a step always reduces to running a script, the whole step is one imperative line invoking it (marked mandatory where needed) — no inline bash block, no rationale narration, no walk-through of what the script does. Push the mechanics into the script and let hooks carry the invariants; a following agent has limited attention and does not need to think about plumbing the script already gets right. Reserve prose for *when* to run and *sequencing*, not *how* it works.
