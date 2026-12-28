#!/usr/bin/env python3
"""The most frequent targeted brands in phishunt's company names and PhishStats titles.

    python3 scripts/phished_brands.py --feeds-public DIR --feeds-private DIR \\
        --from 2026-12-14 --to 2026-12-28 --out build/scorer-v2/brands.txt

Writes at most 500 watchlist labels, the most frequent first. Rules: amendment 3 in
docs/DECISIONS.md. The titles are from a restricted feed, so the list is private and only totals are
printed. Provisional: the list of the evaluation needs the data up to 31 December.
"""

import argparse
import collections
import csv
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SIZE = 500
MIN_LENGTH = 4
MAX_RANK = 10_000
MAX_WORDS = 3
WORD = re.compile(r"[a-z0-9]+")


def company_label(company, ranks):
    """The watchlist label of a company name, or None."""
    label = "".join(WORD.findall(company.lower()))
    return label if label in ranks else None


def title_label(title, ranks, excluded):
    """The longest run of words that is a usable label, then the best rank; or None."""
    words = WORD.findall(title.lower())
    for length in range(MAX_WORDS, 0, -1):
        runs = {"".join(words[i:i + length]) for i in range(len(words) - length + 1)}
        usable = [r for r in runs if len(r) >= MIN_LENGTH and ranks.get(r, MAX_RANK + 1) <= MAX_RANK
                  and r not in excluded]
        if usable:
            return min(usable, key=ranks.get)
    return None


def rows(folder, first, end):
    """The rows of a feed first seen from one day to before another; dates compare as text."""
    for file in sorted(folder.glob("*/*.csv")):
        with file.open(newline="") as f:
            for row in csv.DictReader(f):
                if first <= row["first_seen"][:10] < end:
                    yield row


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--feeds-public", type=Path, required=True)
    parser.add_argument("--feeds-private", type=Path, required=True)
    parser.add_argument("--from", dest="first", required=True)
    parser.add_argument("--to", dest="end", required=True, help="the day after the last one")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    watchlist = json.loads((ROOT / "data/watchlist/watchlist-v1.json").read_text())["brands"]
    ranks = {b["label"]: b["tranco_rank"] for b in watchlist}
    config = ROOT / "config"
    excluded = set((config / "keywords.txt").read_text().split())
    excluded |= set((config / "ordinary-words-v2.txt").read_text().split())
    excluded |= {line.split()[0] for line in (config / "stopwords-v2.txt").read_text().splitlines()
                 if line.endswith(" EXACT_WORD")}

    count = collections.Counter()
    seen = collections.Counter()
    for row in rows(args.feeds_public / "data/phishunt", args.first, args.end):
        if row["ct_only"] != "true":
            label = company_label(row["company"], ranks)
            seen["companies"] += 1
            seen["companies mapped"] += label is not None
            count[label] += 1
    for row in rows(args.feeds_private / "data/phishstats_titles", args.first, args.end):
        label = title_label(row["title"], ranks, excluded)
        seen["titles"] += 1
        seen["titles mapped"] += label is not None
        count[label] += 1
    del count[None]
    labels = sorted(count, key=lambda b: (-count[b], ranks[b]))[:SIZE]
    args.out.write_text("".join(b + "\n" for b in labels))
    print(dict(seen), "brands", len(labels))


if __name__ == "__main__":
    main()
