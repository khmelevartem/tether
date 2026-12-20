#!/usr/bin/env bash
# Stop hook. Only clean up merged issue branches in linked Codex worktrees.
set -euo pipefail
root=$(git rev-parse --show-toplevel)
main=$(git rev-parse --path-format=absolute --git-common-dir)
main=$(dirname "$main")
refreshed=false
while IFS= read -r -d '' row; do
  case "$row" in
    "worktree "*) path=${row#worktree }; continue ;;
    "branch refs/heads/codex/"*) branch=${row#branch refs/heads/} ;;
    *) continue ;;
  esac
  [[ "$branch" =~ ^codex/[0-9]+- ]] || continue
  [[ "$path" != "$root" && "$path" != "$main" && "$path" == */.codex/worktrees/* ]] || continue
  if ! $refreshed; then
    git fetch --prune origin --quiet || exit 0
    refreshed=true
  fi
  git show-ref --quiet "refs/remotes/origin/$branch" && continue
  head=$(git -C "$path" rev-parse HEAD) || continue
  merged=$(gh pr list --state merged --head "$branch" --json headRefOid --jq '.[].headRefOid') || continue
  grep -Fxq "$head" <<<"$merged" || continue
  git worktree remove "$path" && git branch -d "$branch" || true
done < <(git worktree list --porcelain -z)
