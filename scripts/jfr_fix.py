#!/usr/bin/env python3
"""Compares the allocations of one method in two runs of make jfr-local, before and after a change, as
results/raw/jfr/fix_<run_id>.csv, with the run id and commit of the second. Stdlib only.

    python3 scripts/jfr_fix.py <run_id before> <run_id after> TileClient.readCapped
"""

import csv
import json
import sys
from pathlib import Path

RAW = Path(__file__).resolve().parent.parent / "results/raw/jfr"


def sites(run_id: str) -> dict:
    with (RAW / f"{run_id}-allocations.csv").open(newline="") as f:
        return {r["site"]: int(r["bytes"]) for r in csv.DictReader(f)}


def main(before_id: str, after_id: str, method: str) -> None:
    runs = [json.loads((RAW / f"{r}.json").read_text()) for r in (before_id, after_id)]
    if len({(r["digest"], r["entries"]) for r in runs}) != 1:
        sys.exit("the two runs differ in their alerts or entries")
    before, after = sites(before_id), sites(after_id)
    names = [s for s in before | after if s == method or s.startswith(method + " > ")]
    if not names:
        sys.exit(f"no allocations of {method}")
    rows = [(s, before.get(s, 0), after.get(s, 0)) for s in names]
    rows.append((f"{method}, all", sum(r[1] for r in rows), sum(r[2] for r in rows)))
    rows.append(("whole process", before["total"], after["total"]))
    origin = [after_id, runs[1]["env"], runs[1]["git_sha"]]
    with (RAW / f"fix_{after_id}.csv").open("w", newline="") as f:
        out = csv.writer(f, lineterminator="\n")
        out.writerow(
            ["site", "bytes_before", "bytes_after", "run_id_before", "run_id", "env", "git_sha"]
        )
        out.writerows([*r, before_id, *origin] for r in rows)
    for site, old, new in rows:
        print(f"{site}: {old / 1e9:.2f} GB before, {new / 1e9:.2f} GB after")


if __name__ == "__main__":
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    main(*sys.argv[1:])
