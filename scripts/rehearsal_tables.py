#!/usr/bin/env python3
"""More tables from the saved scores of the rehearsal, for information only (amendment 5).

    build/results-venv/bin/python scripts/rehearsal_tables.py --data build/scorer-v3 \\
        --baselines build/scorer-v2 --rehearsal results/raw/scorer_rehearsal/<run>.json

No decision depends on them; the definitions are in docs/DECISIONS.md (amendment 5). Nothing is
trained: the scores are those that scripts/rehearse.py left in --data, and the script stops if they
do not give the table of --rehearsal again. Output and result file have totals only; the domains they
name are from the public CT logs, without saying which are listed.
"""

import argparse
import datetime
import json
import os
import secrets
import sys
from pathlib import Path

import numpy as np

import compare_detectors as baselines
import rehearse
import scorer_v3 as v3

RESULTS = v3.ROOT / "results/raw/scorer_rehearsal_tables"
FIRSTCERT_SCORERS = ("V1", "v2", "v3", "v3 without brand features")
RANKINGS = ("with hosting", "own domains only")
FIRST = 50


def saved_scores(data, name, brands_file, tranco_domains, private):
    """What rehearse.detectors returned, without computing the scores again."""
    work = data / f"rehearsal-{name}"
    scores, details, helped = {}, {}, {}
    for scorer in FIRSTCERT_SCORERS:
        scores[scorer], details[scorer] = baselines.read(work / f"{scorer}.tsv")
    for pc in ("phishing_catcher", "pc_top500"):
        every, _ = baselines.read(work / f"{pc}.tsv")
        scores[pc] = {d: s for d, s in every.items() if s >= baselines.PC_LOWEST}
        helped[pc] = {d: s + baselines.PC_LETS_ENCRYPT for d, s in every.items()}
    whole, _ = baselines.dnstwist(brands_file.read_text().split(), tranco_domains, private)
    with (data / f"domains-{name}.tsv").open() as f:
        scores["dnstwist"] = {d: 1.0 for d in (line.split("\t", 1)[0] for line in f) if d in whole}
    return scores, details, helped


def joined_campaigns(domains):
    """Groups of domains that share a campaign key, directly or through others."""
    groups = []
    for domain in sorted(domains):
        keys, members = rehearse.campaign_keys(domain), {domain}
        apart = []
        for other_keys, others in groups:
            if keys & other_keys:
                keys, members = keys | other_keys, members | others
            else:
                apart.append((other_keys, others))
        groups = [*apart, (keys, members)]
    return [members for _, members in groups]


def with_brand(data, name, domains, work):
    """The domains with a brand feature of v3 in one of their names."""
    names, rows = work / f"tested-{name}.tsv", []
    with names.open("w") as out:
        for domain, found in v3.by_domain(data / f"names-{name}.tsv"):
            if domain in domains:
                out.writelines(f"{domain}\t{n}\n" for n in found)
                rows += [domain] * len(found)
    pieces = work / f"tested-{name}.bin"
    v3.java("pieces", "--index", v3.INDEX, "--names", names, "--out", pieces)
    counts = np.fromfile(f"{pieces}.counts", "<i4")
    if len(counts) != len(rows) or set(rows) != set(domains):
        raise ValueError("the features do not belong to these names")
    brand = v3.kind_of(np.fromfile(pieces, "<i4")) == v3.KINDS.index("brand")
    owner = np.repeat(np.arange(len(rows)), counts)
    return {rows[i] for i in np.unique(owner[brand])}


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--baselines", type=Path, required=True)
    parser.add_argument("--rehearsal", type=Path, required=True)
    args = parser.parse_args()
    if v3.git("status", "--porcelain", "--untracked-files=no"):
        sys.exit("commit first: the tables must come from a known state")
    now = datetime.datetime.now(datetime.timezone.utc)
    run_id = f"{now:%Y%m%dT%H%M%SZ}-{secrets.token_hex(3)}"
    before = json.loads(args.rehearsal.read_text())
    listed = v3.read_listings(args.data / "listings.tsv")
    brands_file = args.baselines / "brands.txt"
    tranco_domains, _ = baselines.watchlist_domains()
    work = args.data / "tables"
    work.mkdir(exist_ok=True)

    totals, table, first, places, hits = {}, {}, {}, {}, {}
    for name in rehearse.SLICES:
        with (args.data / f"domains-{name}.tsv").open() as f:
            lines = [line.rstrip("\n").split("\t") for line in f]
        hosting = {d for d, _, h in lines if h == "1"}
        tested = rehearse.test_domains(listed, {d: int(t) for d, t, _ in lines})
        del lines
        brand = with_brand(args.data, name, set(tested), work)
        own = set(tested) - hosting
        groups = {"all": set(tested), "brand match": brand, "no brand match": set(tested) - brand,
                  "own domains": own, "own domains, brand match": own & brand,
                  "own domains, no brand match": own - brand,
                  "hosting": set(tested) & hosting}
        totals[name] = {g: len(m) for g, m in groups.items()}
        scores, details, helped = saved_scores(
            args.data, name, brands_file, tranco_domains, args.baselines)
        table[name], first[name], places[name], hits[name] = {}, {}, {}, {}
        for ranking in RANKINGS:
            shown = scores
            if ranking == "own domains only":
                shown = {k: {d: s for d, s in v.items() if d not in hosting}
                         for k, v in scores.items()}
            found = {}
            for detector, s in shown.items():
                found[detector] = {k: rehearse.caught(s, {d: s[d] for d in tested if d in s}, k)
                                   for k in rehearse.CUTS}
            for detector, s in helped.items():
                of_tested = {d: s[d] for d in tested if d in s and (
                    shown is scores or d not in hosting)}
                found[f"{detector}, 10 points more for the test domains only"] = {
                    k: rehearse.caught(shown[detector], of_tested, k) for k in rehearse.CUTS}
            table[name][ranking] = {
                d: {str(k): {g: len(hit & m) for g, m in groups.items()} for k, hit in by_cut.items()}
                for d, by_cut in found.items()}
            hits[name][ranking] = found["v3"]
            first[name][ranking] = rehearse.first_places(shown["v3"], details["v3"], FIRST)
            places[name][ranking] = {
                d: {str(k): {"places": len(top), "on hosting": sum(x in hosting for x in top)}
                    for k in rehearse.CUTS
                    for top in [[x for _, x in rehearse.ranked(s, k)]]} for d, s in shown.items()}
        # The same numbers as in the rehearsal, or something is wrong.
        for detector, by_cut in before["table"][name]["caught"].items():
            for k, by_group in by_cut.items():
                again = table[name]["with hosting"][detector][k]
                if any(again[g] != by_group[g] for g in ("all", "own domains", "hosting")):
                    sys.exit(f"not the numbers of the rehearsal: {name}, {detector}, {k}")
        print(name, "as in the rehearsal", flush=True)

    names = list(rehearse.SLICES)
    totals["both"] = {g: sum(totals[s][g] for s in names) for g in totals[names[0]]}
    table["both"] = {r: {d: {k: {g: sum(table[s][r][d][k][g] for s in names) for g in by_group}
                             for k, by_group in by_cut.items()} for d, by_cut in by_detector.items()}
                     for r, by_detector in table[names[0]].items()}
    campaigns = {}
    for ranking in RANKINGS:
        campaigns[ranking] = {}
        for k in rehearse.CUTS:
            caught = set().union(*(hits[s][ranking][k] for s in names))
            sizes = sorted((len(c) for c in joined_campaigns(caught)), reverse=True)
            campaigns[ranking][str(k)] = {"domains": len(caught), "campaigns": len(sizes),
                                          "sizes": sizes}
    result = {
        "kind": "scorer_rehearsal_tables", "run_id": run_id, "env": os.environ.get("FC_ENV", "local"),
        "git_sha": v3.git("rev-parse", "HEAD"), "rehearsal": before["run_id"],
        "note": "for information only, computed after amendment 5; no decision depends on it",
        "test_domains": totals, "caught": table, "campaigns_of_v3_catches": campaigns,
        "places": places, "first_of_v3": first}
    RESULTS.mkdir(parents=True, exist_ok=True)
    path = RESULTS / f"{run_id}.json"
    path.write_text(json.dumps(result, indent=1) + "\n")
    print("results", path)


if __name__ == "__main__":
    main()
