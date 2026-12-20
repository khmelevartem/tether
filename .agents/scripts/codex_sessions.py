#!/usr/bin/env python3
"""Read Codex JSONL session metadata and token usage without printing messages."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess

HOME = Path(os.getenv("CODEX_HOME") or "~/.codex").expanduser()


def rollouts(suffix=""):
    for folder in ("sessions", "archived_sessions"):
        yield from (HOME / folder).rglob(f"rollout-*{suffix}.jsonl")


def transcript(thread=None):
    thread = thread or os.getenv("CODEX_THREAD_ID")
    if thread and re.fullmatch(r"[a-zA-Z0-9-]+", thread):
        return next(rollouts("-" + thread), None)


def usage(line):
    if b'"token_count"' in line:
        try:
            event = json.loads(line)
        except ValueError:
            return
        payload = event.get("payload") or {}
        if event.get("type") == "event_msg" and payload.get("type") == "token_count":
            return payload.get("info")


def latest_context(path):
    if path:
        with open(path, "rb") as f:
            f.seek(max(0, f.seek(0, 2) - 128_000))
            for line in reversed(f.readlines()):
                info = usage(line)
                if info and info.get("last_token_usage"):
                    return info["last_token_usage"]["input_tokens"], info.get("model_context_window")


def metadata(path):
    try:
        with path.open("rb") as f:
            event = json.loads(f.readline())
        if event.get("type") == "session_meta":
            return event["payload"]
    except (OSError, ValueError, KeyError):
        pass
    return {}


def project_sessions():
    roots = subprocess.check_output(["git", "worktree", "list", "--porcelain", "-z"], text=True)
    roots = [Path(row[9:]) for row in roots.split("\0") if row.startswith("worktree ")]
    remote = subprocess.run(["git", "remote", "get-url", "origin"], capture_output=True, text=True).stdout.strip()
    for path in rollouts():
        meta = metadata(path)
        cwd = Path(meta.get("cwd") or ".")
        if (remote and (meta.get("git") or {}).get("repository_url") == remote) or any(
                root == cwd or root in cwd.parents for root in roots):
            yield path, meta


def summary(path):
    total = {}
    peak = samples = 0
    window = None
    with path.open("rb") as f:
        for line in f:
            info = usage(line)
            if not info or not info.get("last_token_usage"):
                continue
            current = info["last_token_usage"]["input_tokens"]
            peak = max(peak, current)
            window = info.get("model_context_window") or window
            # Rate-limit updates can repeat a cumulative usage record.
            if info.get("total_token_usage") and info["total_token_usage"] != total:
                total = info["total_token_usage"]
                samples += 1
    return dict(total, peak=peak, window=window, samples=samples)


def parent(meta):
    source = meta.get("source")
    if isinstance(source, dict):
        sub = source.get("subagent")
        if isinstance(sub, dict):
            return sub.get("thread_spawn", {}).get("parent_thread_id")


def report(path, sessions):
    main = summary(path)
    if not main["samples"]:
        print("No Codex token totals available.")
        return
    print(f"session={path.name} requests={main['samples']} peak={main['peak']:,} window={main['window']}")
    print(f"input={main['input_tokens']:,} cached={main.get('cached_input_tokens', 0):,} "
          f"output={main['output_tokens']:,}")
    thread = metadata(path).get("id")
    children = [(p, m) for p, m in sessions if thread and parent(m) == thread]
    if children:
        spend = [((m.get("agent_role") or p.stem), summary(p).get("total_tokens", 0)) for p, m in children]
        total = main["total_tokens"] + sum(tokens for _, tokens in spend)
        if total:
            print(f"main share={main['total_tokens']/total:.0%} direct subagents={len(children)}")
        for role, tokens in sorted(spend, key=lambda x: -x[1])[:6]:
            print(f"  {role}: {tokens:,} tokens")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--session", type=Path)
    mode.add_argument("--all", action="store_true")
    mode.add_argument("--find", action="store_true")
    args = parser.parse_args()
    if args.find:
        print(transcript(os.getenv("TETHER_RETRO_THREAD_ID")) or "No matching Codex transcript")
    elif args.all:
        rows = [(p, summary(p), parent(m)) for p, m in project_sessions()]
        peaks = sorted(s["peak"] for _, s, parent_id in rows if not parent_id and s["samples"])
        print(f"sessions={len(peaks)} total tokens incl. subagents={sum(s.get('total_tokens', 0) for _, s, _ in rows):,}")
        if peaks:
            print(f"main peak median={peaks[len(peaks)//2]:,} p90={peaks[len(peaks)*9//10]:,} max={peaks[-1]:,}")
            for p, s, _ in sorted(rows, key=lambda row: -row[1].get("total_tokens", 0))[:12]:
                print(f"{s.get('total_tokens', 0):>12,} tokens  {p.name}")
    else:
        path = args.session or transcript()
        if path:
            report(path, project_sessions())
        else:
            print("No current Codex transcript. Supply --session PATH.")


if __name__ == "__main__":
    main()
