#!/usr/bin/env python3
"""The rehearsal of amendment 4: V1, v2, v3 and the baselines on two December slices.

    build/results-venv/bin/python scripts/rehearse.py --data build/scorer-v3 \\
        --baselines build/scorer-v2

The rules are in docs/DECISIONS.md (amendment 4). Each slice is the test of a v3 trained without any
of its domains. Everything in --data is private (hosts of restricted feeds). The result file and the
output have totals only; the domains they name are from the public CT logs, without saying which are
listed. --baselines has the provisional brand list of amendment 3 and the dnstwist answers.
Needs `./gradlew :app:installDist :phishing-catcher:installDist` and requirements.txt.
"""

import argparse
import collections
import datetime
import json
import os
import re
import resource
import secrets
import sys
import time
from pathlib import Path

import numpy as np

import compare_detectors as baselines
import scorer_v3 as v3

ROOT = Path(__file__).resolve().parent.parent
RESULTS = ROOT / "results/raw/scorer_rehearsal"

# The numbers of amendment 4, set before any result: never change them.
SLICES = {"20261226": "2026-12-26T00:00:00Z", "20261210": "2026-12-10T00:00:00Z"}
CUTS = (125, 500, 1_250)
LEAD_HOURS = 6
CAMPAIGNS = 6
CAMPAIGN_PIECE = 6
MOST_HOSTING = 100


def test_domains(listed, slice_domains):
    """Domain to its feeds: listed at least 6 hours after its first certificate in the slice."""
    out = {}
    for domain, first in slice_domains.items():
        d = listed.get(domain)
        if d is None or d.tranco:
            continue
        feeds = {feed for _, feed, _, _ in d.listings if feed in v3.MAIN_GROUP}
        if feeds and min(worst for *_, worst in d.listings) >= first + LEAD_HOURS * 3_600_000:
            out[domain] = feeds
    return out


def campaign_keys(domain):
    label, suffix = domain.split(".", 1)
    label = re.sub("[0-9]", "0", label)
    keys = {label[i:i + CAMPAIGN_PIECE] for i in range(len(label) - CAMPAIGN_PIECE + 1)}
    if "0" in label or "-" in label:
        keys.add(re.sub("[a-z]", "a", label) + "." + suffix)
    return keys


def campaigns(domains):
    """The largest groups of domains that share a key, found one after the other."""
    left = {d: campaign_keys(d) for d in domains}
    out = []
    for _ in range(CAMPAIGNS):
        sizes = collections.Counter(k for keys in left.values() for k in keys)
        if not sizes:
            break
        largest = min(sizes, key=lambda k: (-sizes[k], k))
        out.append({d for d, keys in left.items() if largest in keys})
        for d in out[-1]:
            del left[d]
    return out


def ranked(scores, count):
    """The first domains of a slice, in the order of the evaluation, with their places."""
    if not scores:
        return []
    lowest = sorted(scores.values(), reverse=True)[min(count, len(scores)) - 1]
    # Only these need their hash. Places are of float32, so a little lower a score can be equal.
    return sorted((baselines.place(d, s), d) for d, s in scores.items()
                  if s >= lowest - 1e-3)[:count]


def caught(scores, tested, cut):
    """The tested domains with a place among the first `cut` ones.

    tested: their scores, the same as in the slice unless a detector is helped on purpose.
    """
    first = ranked(scores, cut)
    if len(first) < cut:
        return set(tested)
    last = first[-1][0]
    return {d for d, s in tested.items() if baselines.place(d, s) <= last}


def detectors(name, data, work, brands_file, tranco_domains, private, configs):
    """Detector to the scores of the slice's domains, and the lines of the FirstCert scorers."""
    names = data / f"names-{name}.tsv"
    scores, details = {}, {}
    for scorer, config in configs.items():
        v3.java("scores", "--index", v3.INDEX, "--scorer", config, "--names", names,
                "--out", work / f"{scorer}.tsv")
        scores[scorer], details[scorer] = baselines.read(work / f"{scorer}.tsv")
    helped = {}
    for pc, words in (("phishing_catcher", None), ("pc_top500", brands_file)):
        lowest = baselines.PC_LOWEST - baselines.PC_LETS_ENCRYPT
        every = baselines.phishing_catcher(names, work / f"{pc}.tsv", lowest, words)
        scores[pc] = {d: s for d, s in every.items() if s >= baselines.PC_LOWEST}
        helped[pc] = {d: s + baselines.PC_LETS_ENCRYPT for d, s in every.items()}
    whole, _ = baselines.dnstwist(brands_file.read_text().split(), tranco_domains, private)
    with (data / f"domains-{name}.tsv").open() as f:
        scores["dnstwist"] = {d: 1.0 for d in (line.split("\t", 1)[0] for line in f) if d in whole}
    return scores, details, helped


def groups_of(tested, listed, largest):
    in_campaign = set().union(*largest) if largest else set()
    groups = {"all": set(tested),
              "own domains": {d for d in tested if not listed[d].hosting},
              "hosting": {d for d in tested if listed[d].hosting}}
    for feed in v3.MAIN_GROUP:
        groups[feed] = {d for d, feeds in tested.items() if feed in feeds}
    groups["without the largest campaigns"] = set(tested) - in_campaign
    return groups


def first_places(scores, details, count):
    top = [d for _, d in ranked(scores, count)]
    return [{"domain": d, "score": round(scores[d], 3), "name": details[d][0],
             "brand": details[d][1] or None} for d in top]


def decision(caught_by, hosting_places):
    """The rule of amendment 4: v3 and why, or a stop."""
    v2_all, v3_all = caught_by["v2"]["all"], caught_by["v3"]["all"]
    v2_own, v3_own = caught_by["v2"]["own domains"], caught_by["v3"]["own domains"]
    better = v3_all > v2_all and v3_own >= v2_own
    crowded = max(hosting_places.values()) > MOST_HOSTING
    return {"catches_more_than_v2": v3_all > v2_all, "not_fewer_own_domains": v3_own >= v2_own,
            "hosting_places_of_the_first_125": hosting_places,
            "result": "v3" if better and not crowded else "stop"}


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--baselines", type=Path, required=True)
    parser.add_argument("--trial", type=Path,
                        help="a folder with small files: no result file, any state of the code")
    args = parser.parse_args()
    if not args.trial and v3.git("status", "--porcelain", "--untracked-files=no"):
        sys.exit("commit first: the rehearsal must run on a known state")
    now = datetime.datetime.now(datetime.timezone.utc)
    run_id = f"{now:%Y%m%dT%H%M%SZ}-{secrets.token_hex(3)}"
    data = args.trial or args.data
    listed = v3.read_listings(data / "listings.tsv")
    brands_file = args.baselines / "brands.txt"
    tranco_domains, _ = baselines.watchlist_domains()

    tested, found, runs, first, timing = {}, {}, {}, {}, {}
    for name, day in SLICES.items():
        started = time.time()
        work = data / f"rehearsal-{name}"
        other = next(s for s in SLICES if s != name)
        with (data / f"domains-{name}.tsv").open() as f:
            first_seen = {line.split("\t")[0]: int(line.split("\t")[1]) for line in f}
        tested[name] = test_domains(listed, first_seen)
        training, matrix, totals = v3.prepare(
            data, listed, [other], v3.millis(day), set(first_seen), work)
        prepared = time.time()
        weights, base = v3.fit(matrix)
        fitted = time.time()
        config = v3.write_config(work / "config", "v3", matrix.features, weights, base)
        difference = v3.largest_difference(matrix, training, weights, base, config, work)
        if difference > 1e-3:
            sys.exit(f"Python and Java give different scores: {difference}")
        matrix.without_brands()
        blind, blind_base = v3.fit(matrix)
        if np.any(blind[v3.kind_of(matrix.features) == v3.KINDS.index("brand")]):
            sys.exit("a brand feature has a weight")
        without = v3.write_config(work / "config", "v3-no-brand", matrix.features, blind, blind_base)
        runs[name] = {"training_before": day, "slice_domains": len(first_seen),
                      "training": totals | matrix.totals,
                      "largest_difference_to_java": round(float(difference), 6)}
        del matrix, training, first_seen
        scores, details, helped = detectors(
            name, data, work, brands_file, tranco_domains, args.baselines,
            {"V1": ROOT / "config/scorer-v1.json", "v2": ROOT / "config/scorer-v2.json",
             "v3": config, "v3 without brand features": without})
        found[name] = {}
        for detector, s in scores.items():
            of_tested = {d: s[d] for d in tested[name] if d in s}
            found[name][detector] = {k: caught(s, of_tested, k) for k in CUTS}
        for detector, s in helped.items():
            of_tested = {d: s[d] for d in tested[name] if d in s}
            found[name][f"{detector}, 10 points more for the test domains only"] = {
                k: caught(scores[detector], of_tested, k) for k in CUTS}
        first[name] = {d: first_places(scores[d], details[d], CUTS[0]) for d in details}
        runs[name]["domains_with_a_score"] = {d: len(s) for d, s in scores.items()}
        timing[name] = {"prepare_s": round(prepared - started), "fit_s": round(fitted - prepared),
                        "all_s": round(time.time() - started)}
        print(name, runs[name], timing[name], flush=True)

    largest = campaigns(set().union(*tested.values()))
    hosting = v3.read_domains([data / f"domains-{s}.tsv" for s in SLICES])
    table = {}
    for name in SLICES:
        groups = groups_of(tested[name], listed, largest)
        table[name] = {"total": {g: len(m) for g, m in groups.items()}, "caught": {
            detector: {str(k): {g: len(hit & m) for g, m in groups.items()}
                       for k, hit in by_cut.items()}
            for detector, by_cut in found[name].items()}}
    names = list(SLICES)
    table["both"] = {
        "total": {g: sum(table[s]["total"][g] for s in names) for g in table[names[0]]["total"]},
        "caught": {d: {k: {g: sum(table[s]["caught"][d][k][g] for s in names) for g in by_group}
                       for k, by_group in by_cut.items()}
                   for d, by_cut in table[names[0]]["caught"].items()}}
    chosen = decision(
        {d: table["both"]["caught"][d]["125"] for d in ("v2", "v3")},
        {s: sum(hosting[t["domain"]] for t in first[s]["v3"]) for s in names})
    summary = {s: {d: {
        "brands": collections.Counter(t["brand"] or "(none)" for t in top).most_common(),
        "suffixes": collections.Counter(v3.suffix_of(t["domain"]) for t in top).most_common(),
        "on_hosting": sum(hosting[t["domain"]] for t in top)}
        for d, top in first[s].items()} for s in names}
    result = {
        "kind": "scorer_rehearsal", "run_id": run_id, "env": os.environ.get("FC_ENV", "local"),
        "git_sha": v3.git("rev-parse", "HEAD"), "runs": runs, "timing": timing,
        "largest_python_mib": resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // 1024,
        "largest_child_mib": resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss // 1024,
        "campaign_sizes": [len(c) for c in largest],
        "campaign_domains_caught_at_125": {
            d: [sum(len(found[s][d][125] & c) for s in names) for c in largest]
            for d in found[names[0]]},
        "table": table, "decision": chosen, "first_125": summary,
        "first": {s: first[s] for s in names}}
    print(json.dumps({k: v for k, v in result.items() if k not in ("first", "runs")}, indent=1))
    if args.trial:
        return
    RESULTS.mkdir(parents=True, exist_ok=True)
    path = RESULTS / f"{run_id}.json"
    path.write_text(json.dumps(result, indent=1) + "\n")
    print("results", path)


if __name__ == "__main__":
    main()
