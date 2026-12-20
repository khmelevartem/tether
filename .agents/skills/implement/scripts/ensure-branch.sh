#!/usr/bin/env bash
# Keep the checkout path stable so the session can continue in place.
set -euo pipefail

issue="${1:?usage: ensure-branch.sh <issue-number>}"
[[ "$issue" =~ ^[0-9]+$ ]] || exit 1
branch=$(git branch --show-current)

case "$branch" in
  "$issue"-*|codex/"$issue"-*|feature/"$issue"-*|docs/"$issue"-*) exit 0 ;;
  ""|main|master|codex/*) ;;
  *) echo "Use a fresh checkout or the branch for #$issue, currently on $branch" >&2; exit 1 ;;
esac
if [[ "$branch" =~ ^codex/[0-9]+- ]]; then
  echo "Already working on another issue on $branch" >&2
  exit 1
fi

slug=$(gh issue view "$issue" --json title -q .title \
  | tr '[:upper:]' '[:lower:]' \
  | sed -E 's/[^a-z0-9]+/-/g; s/^-+//; s/-+$//' \
  | cut -c1-50 | sed -E 's/-+$//')
[ -n "$slug" ] || { echo "empty slug from issue $issue title" >&2; exit 1; }

git switch -c "codex/$issue-$slug"
