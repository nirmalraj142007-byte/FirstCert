#!/usr/bin/env python3
"""How many domains a day stay above the floor of a scorer (amendment 5 in docs/DECISIONS.md).

    build/results-venv/bin/python scripts/volume_check.py --data build/scorer-v3 \\
        --scorer config/scorer-v3.json

--data has names-<slice>.tsv and domains-<slice>.tsv, as for scripts/scorer_v3.py. Writes a result
file with totals only, and ends with 1 if a slice has too few domains.
"""

import argparse
import datetime
import hashlib
import json
import os
import secrets
import sys
from pathlib import Path

import compare_detectors as baselines
import scorer_v3 as v3

RESULTS = v3.ROOT / "results/raw/scorer_volume"

# The numbers of amendment 5, set before any count: never change them.
SLICES = ("20261210", "20261226")
SLICES_A_DAY = 4  # each has 6 hours
LEAST_DOMAINS = 3_000
LEAST_OWN_DOMAINS = 2_000


def count(scores, floor, hosting):
    """The domains of a slice at or above the floor, and four times as many for a day."""
    above = [d for d, s in scores.items() if s >= floor]
    own = sum(not hosting[d] for d in above)
    return {"domains_in_6_hours": len(above), "own_domains_in_6_hours": own,
            "domains_a_day": SLICES_A_DAY * len(above), "own_domains_a_day": SLICES_A_DAY * own,
            "enough": SLICES_A_DAY * len(above) >= LEAST_DOMAINS
                      and SLICES_A_DAY * own >= LEAST_OWN_DOMAINS}


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--scorer", type=Path, required=True)
    args = parser.parse_args()
    now = datetime.datetime.now(datetime.timezone.utc)
    run_id = f"{now:%Y%m%dT%H%M%SZ}-{secrets.token_hex(3)}"
    dirty = "-dirty" if v3.git("status", "--porcelain", "--untracked-files=no") else ""
    floor = json.loads(args.scorer.read_text())["scoreFloor"]
    slices = {}
    for name in SLICES:
        out = args.data / f"volume-{name}.tsv"
        v3.java("scores", "--index", v3.INDEX, "--scorer", args.scorer,
                "--names", args.data / f"names-{name}.tsv", "--out", out)
        scores, _ = baselines.read(out)
        slices[name] = count(scores, floor, v3.read_domains([args.data / f"domains-{name}.tsv"]))
    result = {
        "kind": "scorer_volume", "run_id": run_id, "env": os.environ.get("FC_ENV", "local"),
        "git_sha": v3.git("rev-parse", "HEAD") + dirty, "scorer": args.scorer.stem,
        "scorer_sha256": hashlib.sha256(args.scorer.read_bytes()).hexdigest(), "floor": floor,
        "least_domains_a_day": LEAST_DOMAINS, "least_own_domains_a_day": LEAST_OWN_DOMAINS,
        "slices": slices}
    print(json.dumps(result, indent=1))
    RESULTS.mkdir(parents=True, exist_ok=True)
    (RESULTS / f"{run_id}.json").write_text(json.dumps(result, indent=1) + "\n")
    return 0 if all(s["enough"] for s in slices.values()) else 1


if __name__ == "__main__":
    sys.exit(main())
