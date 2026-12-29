#!/usr/bin/env python3
"""When OpenPhish first listed each host, from the commits of its public repository.

    git clone https://github.com/openphish/public_feed DIR
    python3 scripts/openphish_history.py --repo DIR --commit SHA --out build/feeds/openphish.tsv

Writes host, time of the first commit that shows it and time of the commit before it (empty for the
hosts of the very first commit, whose real time is unknown), tab-separated, times in UTC. Rules:
docs/eval_rules.md. The hosts may not be published: the file belongs under build/, and only totals
are printed.
"""

import argparse
import datetime
import subprocess
from pathlib import Path
from urllib.parse import urlsplit

FEED = "feed.txt"
MARK = "commit "


def host_of(url):
    """The host of a feed line in lowercase, or None."""
    try:
        host = urlsplit(url.strip()).hostname
    except ValueError:
        return None
    return host or None


def first_seen(lines):
    """Host to (first commit, commit before it), from `git log --reverse -p` with MARK and the time."""
    found = {}
    time = before = None
    commits = 0
    for line in lines:
        if line.startswith(MARK):
            commits += 1
            before, time = time, int(line[len(MARK):])
            if before is not None and time < before:
                raise ValueError("the commits are not in the order of their times")
        elif line.startswith("+") and not line.startswith("+++ "):
            host = host_of(line[1:])
            if host and host not in found:
                found[host] = time, before
    return found, commits


def text(seconds):
    if seconds is None:
        return ""
    return datetime.datetime.fromtimestamp(seconds, datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--repo", type=Path, required=True)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    # Added lines are enough: a host is in the feed for the first time when a line with it is added.
    log = subprocess.Popen(
        ["git", "-C", str(args.repo), "log", "--reverse", "--first-parent", "-p", "--no-color",
         "--unified=0", f"--format={MARK}%ct", args.commit, "--", FEED],
        stdout=subprocess.PIPE, text=True, encoding="utf-8", errors="replace")
    found, commits = first_seen(log.stdout)
    if log.wait() != 0 or not commits:
        raise SystemExit("git log failed")
    args.out.write_text("".join(
        f"{host}\t{text(time)}\t{text(before)}\n" for host, (time, before) in sorted(found.items())))
    since = sum(text(time) >= "2025-12-01" for time, _ in found.values())
    print("commits that change the feed", commits, "hosts", len(found), "since 2025-12-01", since)


if __name__ == "__main__":
    main()
