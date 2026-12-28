#!/usr/bin/env python3
"""The test of amendment 3: V1, v2, phishing_catcher, pc_top500 and dnstwist on one slice.

    python3 scripts/compare_detectors.py --names NAMES.tsv --data build/scorer-v2 --trial
    python3 scripts/compare_detectors.py --names NAMES.tsv --data build/scorer-v2

The rules are in docs/DECISIONS.md (2026-12-28, amendment 3). --trial uses the training positives in
place of the test domains and writes no result file: it only shows that the programs work. Without it
the script refuses to run a second time, because the test may be done only once.

Everything in --data is private (hosts of restricted feeds). The result file and the output have
totals only; the domains they name are from the public CT logs, without saying which are listed.
Needs `./gradlew :app:installDist :phishing-catcher:installDist` and uv, which runs dnstwist.
"""

import argparse
import collections
import concurrent.futures
import csv
import datetime
import gzip
import hashlib
import json
import os
import secrets
import struct
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RESULTS = ROOT / "results/raw/scorer_test"
FIRSTCERT = ROOT / "app/build/install/firstcert/bin/firstcert"
PHISHING_CATCHER = ROOT / "baselines/phishing-catcher/build/install/phishing-catcher/bin/phishing-catcher"
TIE_BREAK = "firstcert-tie-break-v1:"  # as DomainRanking.java
CUT = 125
PC_LOWEST = 65
PC_LETS_ENCRYPT = 10
TOP500_POINTS = 60
DNSTWIST = "20250130"


def place(domain, score):
    """Order of the evaluation: the higher score (as float32), then the smaller hash."""
    score = struct.unpack("f", struct.pack("f", score))[0]
    return -score, hashlib.sha256((TIE_BREAK + domain).encode()).hexdigest()


def cut_of(scores):
    """The place of the last domain that is caught, or None if every score is."""
    if len(scores) < CUT:
        return None
    lowest = sorted(scores.values(), reverse=True)[CUT - 1]
    # Only the domains around the cut need their hash.
    return sorted(place(d, s) for d, s in scores.items() if s >= lowest)[CUT - 1]


def caught(scores, cut):
    """The domains with a score that have a place not behind the cut."""
    return {d for d, s in scores.items() if cut is None or place(d, s) <= cut}


def run(command, **kwargs):
    subprocess.run([str(c) for c in command], check=True, stderr=subprocess.DEVNULL, **kwargs)


def read(path):
    """Best score by domain, and the rest of each line."""
    lines = [line.split("\t") for line in path.read_text().splitlines()]
    return {f[0]: float(f[1]) for f in lines}, {f[0]: f[2:] for f in lines}


def firstcert(scorer, names, out):
    env = os.environ | {"JAVA_OPTS": "-Xmx2500m"}
    run([FIRSTCERT, "dataset", "scores", "--index", ROOT / "build/index/watchlist-v1.fcix",
         "--scorer", ROOT / "config" / scorer, "--names", names, "--out", out],
        env=env, stdout=subprocess.DEVNULL)
    return read(out)


def phishing_catcher(names, out, lowest, words=None):
    more = [words, TOP500_POINTS] if words else []
    run([PHISHING_CATCHER, names, out, lowest, *more])
    return read(out)[0]


def permutations(domain):
    """What dnstwist lists for a domain, without a dictionary and without the DNS."""
    out = subprocess.run(["uvx", "-q", f"dnstwist=={DNSTWIST}", "--format", "list", domain],
                         check=True, capture_output=True, text=True).stdout.split()
    return domain, [p for p in out if p != domain]


def dnstwist(brands, tranco_domains, private):
    """The permutations of all brands: whole domains, and labels without the brand's suffix."""
    file = private / f"dnstwist-{len(brands)}.json"
    if not file.exists():
        with concurrent.futures.ThreadPoolExecutor(8) as pool:
            found = dict(pool.map(permutations, [tranco_domains[b] for b in brands]))
        file.write_text(json.dumps(found))
    found = json.loads(file.read_text())
    whole, labels = set(), set()
    for domain, names in found.items():
        suffix = domain[domain.index("."):]
        whole.update(names)
        labels.add(domain.split(".")[0])
        labels.update(n.removesuffix(suffix) for n in names
                      if n.endswith(suffix) and "." not in n.removesuffix(suffix))
    return whole - set(found), labels


def watchlist_domains():
    """The Tranco domain of every brand, by its rank, and every listed domain."""
    data = json.loads((ROOT / "data/watchlist/watchlist-v1.json").read_text())
    with gzip.open(next((ROOT / "data/tranco").glob("*.csv.gz")), "rt") as f:
        by_rank = {int(rank): domain for rank, domain in csv.reader(f)}
    return {b["label"]: by_rank[b["tranco_rank"]] for b in data["brands"]}, set(by_rank.values())


def git(*args):
    return subprocess.run(["git", "-C", str(ROOT), *args], capture_output=True, text=True,
                          check=True).stdout.strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--names", type=Path, required=True)
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--trial", action="store_true")
    args = parser.parse_args()
    if not args.trial and any(RESULTS.glob("*.json")):
        sys.exit("the test has been done: there is no second try on this slice")
    now = datetime.datetime.now(datetime.timezone.utc)
    dirty = "-dirty" if git("status", "--porcelain", "--untracked-files=no") else ""
    if dirty and not args.trial:
        sys.exit("commit first: the test must run on a known state")
    work = args.data / ("trial" if args.trial else "test")
    work.mkdir(exist_ok=True)
    hosts = args.data / ("train.tsv" if args.trial else "test.tsv")
    if args.trial:
        domains = {line.split("\t")[0]: ({"TRAINING"}, False)
                   for line in hosts.read_text().splitlines()}
    else:
        lines = [line.split("\t") for line in (args.data / "test_domains.tsv").read_text().splitlines()]
        domains = {d: (set(feeds.split(",")), shared == "true") for d, feeds, shared in lines}
    slice_domains = {line.split("\t", 1)[0] for line in args.names.open()}
    brands_file = args.data / "brands.txt"
    brands = brands_file.read_text().split()
    tranco_domains, tranco = watchlist_domains()

    detectors = {}  # name: (scores in the slice, scores of the test domains)
    details = {}
    for name, scorer in (("V1", "scorer-v1.json"), ("v2", "scorer-v2.json")):
        scores, details[name] = firstcert(scorer, args.names, work / f"slice-{name}.tsv")
        detectors[name] = scores, firstcert(scorer, hosts, work / f"hosts-{name}.tsv")[0]
    for name, words in (("phishing_catcher", None), ("pc_top500", brands_file)):
        scores = phishing_catcher(args.names, work / f"slice-{name}.tsv", PC_LOWEST, words)
        every = phishing_catcher(hosts, work / f"hosts-{name}.tsv", -1000, words)
        reported = {d: s for d, s in every.items() if s >= PC_LOWEST}
        detectors[name] = scores, reported
        detectors[f"{name}, 10 points more for the test domains only"] = scores, {
            d: s + PC_LETS_ENCRYPT for d, s in every.items() if s + PC_LETS_ENCRYPT >= PC_LOWEST}
        detectors[f"{name}, without Tranco domains in the slice"] = {
            d: s for d, s in scores.items() if d not in tranco}, reported
    whole, labels = dnstwist(brands, tranco_domains, args.data)
    originals = {tranco_domains[b] for b in brands}
    detectors["dnstwist"] = tuple({d: 1.0 for d in side if d in whole}
                                  for side in (slice_domains, domains))
    detectors["dnstwist, every suffix"] = tuple(
        {d: 1.0 for d in side if d.split(".")[0] in labels and d not in originals}
        for side in (slice_domains, domains))

    feeds = sorted({f for fs, _ in domains.values() for f in fs})
    groups = {"all": set(domains),
              "without shared hosting": {d for d, (_, shared) in domains.items() if not shared},
              "shared hosting": {d for d, (_, shared) in domains.items() if shared}}
    groups |= {f: {d for d, (fs, _) in domains.items() if f in fs} for f in feeds}
    groups |= {f"{f} without shared hosting": groups[f] & groups["without shared hosting"]
               for f in feeds}
    sizes = {g: len(members) for g, members in groups.items()}
    print("test domains", sizes)
    result = {}
    found = {}
    for name, (scores, tested) in detectors.items():
        if not set(tested) <= set(domains):
            raise ValueError("a detector scored a domain that is not tested")
        cut = cut_of(scores)
        found[name] = caught(tested, cut)
        result[name] = {
            "slice_domains_with_a_score": len(scores),
            "cut_score": None if cut is None else -cut[0],
            "slice_domains_with_the_cut_score":
                None if cut is None else sum(place(d, s)[0] == cut[0] for d, s in scores.items()
                                             if abs(s + cut[0]) < 1e-3),
            "caught": {g: len(found[name] & members) for g, members in groups.items()},
        }
        print(name, json.dumps(result[name]))
    both = len(found["V1"] & found["v2"])
    chosen = "v2" if len(found["v2"]) > len(found["V1"]) else "V1"
    print("caught by V1 and v2:", both, "chosen:", chosen)

    first = {}
    for name in ("V1", "v2"):
        scores = detectors[name][0]
        ranked = sorted(sorted(scores, key=scores.get, reverse=True)[:CUT * 40],
                        key=lambda d: place(d, scores[d]))[:CUT]
        top = [{"domain": d, "score": round(scores[d], 4), "name": details[name][d][0],
                "brand": details[name][d][1]} for d in ranked]
        first[name] = {
            "brands": collections.Counter(t["brand"] for t in top).most_common(),
            "suffixes": collections.Counter(
                t["domain"].split(".", 1)[1] for t in top).most_common(),
            "domains": top}
        print(name, "brands in the first", CUT, first[name]["brands"])
        print(name, "suffixes in the first", CUT, first[name]["suffixes"])
    for t in first["v2"]["domains"][:50]:
        print("\t".join(map(str, t.values())))

    if args.trial:
        return
    run_id = f"{now:%Y%m%dT%H%M%SZ}-{secrets.token_hex(3)}"
    RESULTS.mkdir(parents=True, exist_ok=True)
    path = RESULTS / f"{run_id}.json"
    path.write_text(json.dumps({
        "kind": "scorer_test", "run_id": run_id, "env": os.environ.get("FC_ENV", "local"),
        "git_sha": git("rev-parse", "HEAD"),
        "slice_from": "2026-12-26T00:00:00Z", "slice_to": "2026-12-26T06:00:00Z",
        "slice_domains": len(slice_domains), "cut": CUT, "brands_in_the_provisional_list": len(brands),
        "test_domains": sizes, "detectors": result, "caught_by_V1_and_v2": both,
        "chosen": chosen, "first": first}, indent=2) + "\n")
    print("results", path)


if __name__ == "__main__":
    main()
