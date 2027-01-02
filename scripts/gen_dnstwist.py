#!/usr/bin/env python3
"""The names of the dnstwist baseline, with a pinned dnstwist in a venv of its own.

    python3 scripts/gen_dnstwist.py

Writes baselines/dnstwist/permutations-v1.txt.gz: lines with # are the header, every other line is a
registrable domain, a tab and the Tranco rank of the brand it was made from, the best one if several
brands give the same name.

The names are made as in the test of December (docs/DECISIONS.md, 2026-12-28, "Test, dnstwist"):
permutations of the brand's own domain on the Tranco list, with every fuzzer that needs no file, and
without asking the DNS. The brands are the first 1,000 of the watchlist and the phished brands of
baselines/top500. Names below another domain (g.oogle.com) are left out, because the detector looks
up registrable domains; so are the domains of the brands themselves.
Needs uv, which downloads Python 3.12 and dnstwist (Apache-2.0).
"""

import collections
import concurrent.futures
import csv
import datetime
import gzip
import json
import os
import secrets
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "baselines/dnstwist/permutations-v1.txt.gz"
VENV = ROOT / "build/dnstwist/venv"
WATCHLIST = ROOT / "data/watchlist/watchlist-v1.json"
TOP500 = ROOT / "baselines/top500/top500-v1.txt"
DNSTWIST = "20250130"  # as in compare_detectors.py
FIRST = 1_000


def run(*command, **kwargs):
    return subprocess.run([str(c) for c in command], check=True, capture_output=True, text=True,
                          **kwargs).stdout


def fuzz(domain):
    """Inside the venv: the fuzzer and the name of everything dnstwist lists for a domain."""
    import dnstwist
    fuzzer = dnstwist.Fuzzer(domain)
    fuzzer.generate()
    return [(p["fuzzer"], p["domain"]) for p in fuzzer.permutations()]


def fuzz_all():
    domains = json.load(sys.stdin)
    with concurrent.futures.ProcessPoolExecutor() as pool:
        json.dump(dict(zip(domains, pool.map(fuzz, domains, chunksize=8))), sys.stdout)


def is_registrable(name, suffix):
    """Whether the name has one label before its suffix: that of the brand or a top-level domain."""
    label = name.removesuffix("." + suffix)
    return "." not in label if label != name else name.count(".") == 1


def brands():
    """Domain to Tranco rank of the chosen brands."""
    watchlist = json.loads(WATCHLIST.read_text())
    with gzip.open(ROOT / f"data/tranco/{watchlist['tranco_list_id']}.csv.gz", "rt") as f:
        by_rank = {int(rank): domain for rank, domain in csv.reader(f)}
    ranks = {b["label"]: b["tranco_rank"] for b in watchlist["brands"]}
    first = sorted(ranks, key=ranks.get)[:FIRST]
    phished = [w for w in TOP500.read_text().split("\n") if w and not w.startswith("#")]
    chosen = {by_rank[ranks[label]]: ranks[label] for label in [*first, *phished]}
    return chosen, len(set(phished) - set(first)), watchlist["tranco_list_id"]


def main():
    python = VENV / "bin/python"
    if not python.exists():
        run("uv", "venv", "-q", "--python", "3.12", VENV)
    run("uv", "pip", "install", "-q", "--python", python, f"dnstwist=={DNSTWIST}")
    version = run(python, "-c", "import dnstwist; print(dnstwist.__version__)").strip()
    if version != DNSTWIST:
        sys.exit(f"dnstwist {version} instead of {DNSTWIST}")
    chosen, added, tranco = brands()
    found = json.loads(run(python, "-I", __file__, "--fuzz", input=json.dumps(list(chosen))))
    best, fuzzers, below = {}, collections.Counter(), 0
    for domain, names in found.items():
        suffix = domain.split(".", 1)[1]
        for fuzzer, name in names:
            if name in chosen:
                continue
            if not is_registrable(name, suffix):
                below += 1
                continue
            fuzzers[fuzzer] += 1
            best[name] = min(best.get(name, chosen[domain]), chosen[domain])
    now = datetime.datetime.now(datetime.timezone.utc)
    dirty = "-dirty" if run("git", "-C", ROOT, "status", "--porcelain", "-uno") else ""
    header = [
        f"dnstwist {version} (Apache-2.0), scripts/gen_dnstwist.py",
        "fuzzers, with the names of each: " + ", ".join(f"{f} {n}" for f, n in fuzzers.most_common()),
        f"brands: {len(chosen)}, the first {FIRST} of {WATCHLIST.name} and {added} more of {TOP500.name};"
        f" their domains on the Tranco list {tranco}",
        f"names: {len(best)}; left out because they are not registrable: {below}",
        "line: registrable domain, tab, Tranco rank of the brand",
        f"generated_at: {now:%Y-%m-%dT%H:%M:%SZ}",
        f"env: {os.environ.get('FC_ENV', 'local')}",
        f"git_sha: {run('git', '-C', ROOT, 'rev-parse', 'HEAD').strip()}{dirty}",
        f"run_id: {now:%Y%m%dT%H%M%SZ}-{secrets.token_hex(3)}",
    ]
    OUT.parent.mkdir(parents=True, exist_ok=True)
    with OUT.open("wb") as raw, gzip.GzipFile("", "wb", 9, raw, mtime=0) as out:
        for line in header:
            out.write(f"# {line}\n".encode())
        for name in sorted(best):
            out.write(f"{name}\t{best[name]}\n".encode())
    print("\n".join(header), f"\n{OUT.relative_to(ROOT)}: {OUT.stat().st_size} bytes")


if __name__ == "__main__":
    if sys.argv[1:] == ["--fuzz"]:
        fuzz_all()
    else:
        main()
