#!/usr/bin/env python3
"""How many of the first domains of a slice have no stored alert (docs/DECISIONS.md, 2026-12-29).

    build/results-venv/bin/python scripts/stored_domains.py --data build/scorer-v3 \\
        --scorer config/scorer-v3.json --slice 20261210=build/tuning/slice \\
        --slice 20261226=build/tuning/slice-20261226

Since migration V5 the database keeps one alert per certificate, brand and registrable domain, so none
may be lost; the run of 2026-12-29 is from before, with one per certificate and brand. --data has
domains-<slice>.tsv, as for scripts/scorer_v3.py. Prints and writes totals only.
"""

import argparse
import datetime
import json
import os
import secrets
from pathlib import Path

import rehearse
import scorer_v3 as v3

RESULTS = v3.ROOT / "results/raw/stored_domains"

# As asked, and the numbers that stand for a day because a slice has 6 hours.
RANKINGS = {"own domains only": (125, 500), "with hosting": (500, 2_000)}


def lost(best, stored, places):
    """Of the first domains: how many have no stored alert, and how many a lower stored score."""
    first = [d for _, d in rehearse.ranked(best, places)]
    return {"places": len(first), "lost": sum(d not in stored for d in first),
            "stored_with_a_lower_score": sum(d in stored and stored[d] < best[d] for d in first)}


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--scorer", type=Path, required=True)
    parser.add_argument("--slice", action="append", required=True, help="<name>=<folder>")
    args = parser.parse_args()
    now = datetime.datetime.now(datetime.timezone.utc)
    run_id = f"{now:%Y%m%dT%H%M%SZ}-{secrets.token_hex(3)}"
    dirty = "-dirty" if v3.git("status", "--porcelain", "--untracked-files=no") else ""
    sha = v3.git("rev-parse", "HEAD") + dirty
    slices = {}
    for name, folder in (s.split("=", 1) for s in args.slice):
        out = args.data / f"stored-{name}.tsv"
        v3.java("stored-domains", "--index", v3.INDEX, "--scorer", args.scorer, "--slice", folder,
                "--out", out)
        lines = [line.split("\t") for line in out.read_text().splitlines()]
        best = {d: float(s) for d, s, _ in lines}
        stored = {d: float(s) for d, _, s in lines if s}
        hosting = v3.read_domains([args.data / f"domains-{name}.tsv"])
        own = {d: s for d, s in best.items() if not hosting[d]}
        slices[name] = {
            "domains_above_the_floor": len(best), "lost": len(best) - len(stored),
            "own_domains_above_the_floor": len(own), "own_domains_lost": sum(d not in stored for d in own),
            "first": {r: {str(k): lost(own if r == "own domains only" else best, stored, k)
                          for k in cuts} for r, cuts in RANKINGS.items()}}
        print(name, json.dumps(slices[name], indent=1), flush=True)
    RESULTS.mkdir(parents=True, exist_ok=True)
    path = RESULTS / f"{run_id}.json"
    path.write_text(json.dumps({
        "kind": "stored_domains", "run_id": run_id, "env": os.environ.get("FC_ENV", "local"),
        "git_sha": sha, "scorer": args.scorer.stem, "slices": slices}, indent=1) + "\n")
    print("results", path)


if __name__ == "__main__":
    main()
