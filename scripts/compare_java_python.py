#!/usr/bin/env python3
"""Compares the detectors of app with the Python versions of the December tests, name by name.

    build/results-venv/bin/python scripts/compare_java_python.py --names build/scorer-v3/names-20261226.tsv

Draws 10,000 names of a slice (seed 20270102) and prints, for each detector, how many names have
another score in app than in Python:
  firstcert  the weights of scorer v3 added up as scripts/scorer_v3.py does it
  pc         score_domain() of the original phishing_catcher at the pinned commit
  pc_top500  the same where every brand of the list has at least 70 points
  dnstwist   the names of scripts/gen_dnstwist.py in a Python dictionary
Then the same against the settings of December (60 points, the provisional list, one score for every
dnstwist name) with the reason for every difference. Output: totals only. The names file is private.
Needs `./gradlew :app:installDist`, scripts/pc_diff.py run once, and requirements.txt.
"""

import argparse
import collections
import gzip
import json
import math
import os
import random
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FIRSTCERT = ROOT / "app/build/install/firstcert/bin/firstcert"
INDEX = ROOT / "build/index/watchlist-v1.fcix"
ORIGINAL = ROOT / "build/tmp/pc_diff/phishing_catcher"
PYTHON_38 = ROOT / "build/tmp/pc_diff/venv/bin/python"
TOP500 = ROOT / "baselines/top500/top500-v1.txt"
PERMUTATIONS = ROOT / "baselines/dnstwist/permutations-v1.txt.gz"
SEED = 20270102
COUNT = 10_000
LOWEST = 65
# With the lowest floors, so that more names are compared than a replay would store.
DETECTORS = f"firstcert,pc:{LOWEST},pc_top500:{LOWEST},dnstwist"
NAMES = {0: "firstcert", 1: "pc", 2: "pc_top500", 3: "dnstwist"}


def original(src):
    """Inside the venv of pc_diff.py: score_domain() of every name for every set of more keywords."""
    sys.path.insert(0, src)
    import catch_phishing
    import yaml
    with open(catch_phishing.suspicious_yaml) as f:
        rules = yaml.safe_load(f)
    with open(catch_phishing.external_yaml) as f:
        external = yaml.safe_load(f)
    for table in ("keywords", "tlds"):
        if external[table] is not None:
            rules[table].update(external[table])
    asked = json.load(sys.stdin)
    out = []
    for more in asked["keywords"]:
        known = rules["keywords"]
        if asked["raise"].pop(0):  # a brand that the original knows with fewer points gets ours
            more = {w: max(p, known.get(w, 0)) for w, p in more.items()}
            catch_phishing.suspicious = {**rules, "keywords": {**known, **more}}
        else:
            catch_phishing.suspicious = {**rules, "keywords": {**more, **known}}
        out.append([catch_phishing.score_domain(n) for n in asked["names"]])
    json.dump({"scores": out, "known": rules["keywords"]}, sys.stdout)


def java(command, *args):
    subprocess.run([str(FIRSTCERT), "dataset", command, "--index", str(INDEX), *map(str, args)],
                   check=True, cwd=ROOT, env=os.environ | {"JAVA_OPTS": "-Xmx1200m"},
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def v3_scores(names_file, work, count):
    """Scores of scorer v3, added up here from the features and the weights file."""
    import numpy as np
    java("pieces", "--names", names_file, "--out", work / "pieces.bin")
    counts = np.fromfile(work / "pieces.bin.counts", "<i4")
    features = np.fromfile(work / "pieces.bin", "<i4")
    config = json.loads((ROOT / "config/scorer-v3.json").read_text())
    table = np.fromfile(ROOT / "config" / config["weightsFile"], [("feature", ">i4"), ("weight", ">f4")])
    weights = dict(zip(table["feature"].tolist(), table["weight"].tolist()))
    ends = np.cumsum(counts)
    if len(counts) != count:
        raise ValueError("the features do not belong to these names")
    rows = [features[e - c:e].tolist() for c, e in zip(counts, ends)]
    return [max(0.0, config["base"] + sum(weights.get(f, 0.0) for f in r)) for r in rows], config["scoreFloor"]


def brands(path):
    return [w for w in path.read_text().split("\n") if w and not w.startswith("#")]


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--names", type=Path, required=True)
    parser.add_argument("--december", type=Path, default=ROOT / "build/scorer-v2")
    args = parser.parse_args()
    with args.names.open() as f:
        drawn = sorted(random.Random(SEED).sample(f.readlines(), COUNT))
    # One domain a name, or equal features within a domain would be counted once.
    names = [line.rstrip("\n").split("\t")[1] for line in drawn]
    domains = [line.split("\t")[0] for line in drawn]
    final, provisional = brands(TOP500), brands(args.december / "brands.txt")
    with tempfile.TemporaryDirectory(dir=ROOT / "build") as tmp:
        work = Path(tmp)
        sample = work / "names.tsv"
        sample.write_text("".join(drawn))
        apart = work / "apart.tsv"
        apart.write_text("".join(f"{i}\t{n}\n" for i, n in enumerate(names)))
        java("detector-scores", "--detectors", DETECTORS, "--names", sample, "--out", work / "java.tsv")
        java("detector-scores", "--detectors", DETECTORS, "--names", sample, "--lets-encrypt", "--out",
             work / "java-le.tsv")
        v3, floor = v3_scores(apart, work, COUNT)
        given, helped = ({d: {} for d in NAMES} for _ in range(2))
        for file, into in (("java.tsv", given), ("java-le.tsv", helped)):
            for line in (work / file).read_text().splitlines():
                name, detector, score = line.split("\t")
                old = into[int(detector)].get(name, -math.inf)
                into[int(detector)][name] = max(old, float(score))
    answer = json.loads(subprocess.run(
        [PYTHON_38, "-I", __file__, "--original", ORIGINAL], check=True, capture_output=True, text=True,
        input=json.dumps({"names": names, "raise": [False, True, False], "keywords": [
            {}, dict.fromkeys(final, 70), dict.fromkeys(provisional, 60)]})).stdout)
    pc, top, december = answer["scores"]
    with gzip.open(PERMUTATIONS, "rt") as f:
        ranks = dict(line.rstrip("\n").split("\t") for line in f if not line.startswith("#"))
    twist = [1 + 1 / math.log10(int(ranks[d]) + 9) if d in ranks else None for d in domains]

    def compare(title, java_scores, python, tolerance=0.0):
        differ = [n for n, p in zip(names, python)
                  if (n in java_scores) != (p is not None)
                  or p is not None and abs(java_scores[n] - p) > tolerance]
        print(f"{title}: {len(names)} names, {len(java_scores)} stored by app, "
              f"{sum(p is not None for p in python)} by Python, {len(differ)} differ")
        return differ

    def reached(scores, lowest, more=0):
        return [s + more if s + more >= lowest else None for s in scores]

    stored = {n: s for n, s in given[0].items()}
    compare("firstcert, scorer v3 from its floor on", stored, reached(v3, floor), 1e-3)
    compare("pc", given[1], reached(pc, LOWEST))
    compare("pc, issued by Let's Encrypt", helped[1], reached(pc, LOWEST, 10))
    compare("pc_top500", given[2], reached(top, LOWEST))
    compare("pc_top500, issued by Let's Encrypt", helped[2], reached(top, LOWEST, 10))
    compare("dnstwist", given[3], twist, 1e-9)

    differ = set(compare("pc_top500 against December's settings", given[2], reached(december, LOWEST)))
    known = answer["known"]
    raised = {w for w in final if known.get(w, 70) < 70}
    reasons = collections.Counter()
    for n, a, b in zip(names, top, december):
        if n not in differ:
            continue
        ours = {w for w in final if w in n and w not in known}
        theirs = {w for w in provisional if w in n and w not in known}
        why = []
        if ours != theirs:
            why.append("another list of brands")
        if ours & theirs:
            why.append("70 points instead of 60")
        higher = {w for w in raised if w in n}
        if higher:
            why.append("70 points for a brand the original has with fewer")
        rest = a - b - 70 * len(ours) + 60 * len(theirs) - sum(70 - known[w] for w in higher)
        if rest > 0 and rest % 70 == 0:
            why.append("typos of brands count")
        elif rest:
            why.append("unexplained")
        reasons[" and ".join(why) or "unexplained"] += 1
    print("  why:", dict(reasons.most_common()))
    old = json.loads((args.december / "dnstwist-59.json").read_text())
    before = set().union(*old.values()) - set(old)
    now = {d for d in set(domains) if d in ranks}
    print(f"dnstwist domains among these names: now {len(now)}, with December's {len(before & set(domains))}")
    everywhere = {line.split("\t", 1)[0] for line in args.names.open()}
    hits, hits_before = {d for d in everywhere if d in ranks}, everywhere & before
    print(f"dnstwist domains in the whole slice ({len(everywhere)} domains): now {len(hits)}, "
          f"December {len(hits_before)}, of those no longer {len(hits_before - hits)}")


if __name__ == "__main__":
    if sys.argv[1:2] == ["--original"]:
        original(sys.argv[2])
    else:
        main()
