#!/usr/bin/env python3
"""The phished-brand list for phishing_catcher: the brands that phishing of late December 2026 imitated.

    python3 scripts/build_top500.py --feeds-public build/feeds/pub --public-commit SHA \\
        --feeds-private build/feeds/priv --private-commit SHA

Counts the companies of phishunt (the rows of our data branch and what its API has in addition) and
the page titles of PhishStats, first seen from 14 to 31 December 2026, and writes the most frequent
watchlist labels, at most 500, to baselines/top500/top500-v1.txt. The rule is in docs/eval_rules.md.
How names become labels is in baselines/top500/brand_aliases.csv and, for everything else, in
`company_label` and `title_label`.

The titles are from a restricted feed: only the labels and totals are written. unmapped.txt has
names from phishunt alone.
"""

import argparse
import collections
import csv
import io
import json
import re
import subprocess
import tarfile
import time
import unicodedata
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import poll_feeds
from phished_brands import MAX_RANK, MAX_WORDS, MIN_LENGTH

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "baselines/top500"
API = "https://phishunt.io/api/v1/domains"
PAGE = 1000
MAX_OFFSET = 10_000
PAUSE_SECONDS = 0.6  # the API allows 20 requests in 10 seconds
FIRST = "2026-12-14T00:00:00Z"
END = "2027-01-01T00:00:00Z"
SIZE = 500

CJK = "\u3040-\u30ff\u3400-\u9fff"
WORD = re.compile(f"[a-z0-9]+|[{CJK}]+")
# Letters that look like Latin ones and that NFKD leaves as they are.
LOOKALIKES = str.maketrans(
    "αεικνορτυχ" "асеіјкорѕтухһԁ" "ꓐꓑꓓꓔꓖꓗꓙꓚꓜꓝꓟꓠꓡꓢꓣꓦꓧꓪꓫꓬꓮꓰꓲꓳꓴ" "ɠɡɩıøłđ",
    "aeiknoptux" "aceijkopstuxhd" "bpdtgkjczfmnlsrvhwxyaeiou" "ggiiold")


def words(text):
    """Lowercase words without accents; letters made to look like Latin ones become Latin."""
    plain = unicodedata.normalize("NFKD", text).casefold().translate(LOOKALIKES)
    plain = "".join(c for c in plain if not unicodedata.combining(c))
    return WORD.findall(plain)


class Aliases:
    """The names of brand_aliases.csv as words, the longest first."""

    def __init__(self, rows, ranks):
        self.labels = {}
        self.never = set()
        for row in rows:
            name = " ".join(words(row["name"]))
            if not name or name in self.labels or name in self.never:
                raise ValueError(f"alias empty or there twice: {row['name']}")
            if row["label"]:
                if row["label"] not in ranks:
                    raise ValueError(f"not in the watchlist: {row['label']}")
                self.labels[name] = row["label"]
            else:
                self.never.add(name)
        self.never_joined = {n.replace(" ", "") for n in self.never}
        self.by_length = sorted(self.labels, key=lambda n: (-len(n), n))

    def company(self, company):
        """The label of a name that is a whole alias, with or without blanks; or None."""
        joined = "".join(words(company))
        return next((self.labels[n] for n in self.by_length if n.replace(" ", "") == joined), None)

    def title(self, title_words):
        """The label of the longest alias in a title, or None."""
        text = f" {' '.join(title_words)} "
        return next((self.labels[n] for n in self.by_length if bounded(n) in text), None)


def bounded(name):
    """Latin words count only as a whole; Chinese and Japanese is written without blanks."""
    return (" " if name[0].isascii() else "") + name + (" " if name[-1].isascii() else "")


def company_label(company, aliases, ranks):
    """The alias, or the watchlist label that is exactly this name; or None."""
    joined = "".join(words(company))
    return aliases.company(company) or (joined if joined in ranks else None)


def title_label(title, aliases, ranks, excluded):
    """The longest alias, or else the longest run of up to three words that is a usable label."""
    found = words(title)
    label = aliases.title(found)
    if label:
        return label
    for length in range(MAX_WORDS, 0, -1):
        runs = {"".join(found[i:i + length]) for i in range(len(found) - length + 1)}
        usable = [r for r in runs if len(r) >= MIN_LENGTH and ranks.get(r, MAX_RANK + 1) <= MAX_RANK
                  and r not in excluded and r not in aliases.never_joined]
        if usable:
            return min(usable, key=ranks.get)
    return None


def in_window(first_seen):
    """Times in this format compare as text."""
    return FIRST <= first_seen < END


def read_commit(repository, commit, folder):
    """The rows of all CSV files below a folder of a commit, each listing once."""
    tar = subprocess.run(["git", "-C", str(repository), "archive", commit, folder],
                         check=True, capture_output=True).stdout
    seen = set()
    with tarfile.open(fileobj=io.BytesIO(tar)) as files:
        for member in sorted(files.getmembers(), key=lambda m: m.name):
            if member.name.endswith(".csv"):
                text = files.extractfile(member).read().decode()
                for row in csv.DictReader(io.StringIO(text, newline="")):
                    key = (row["host"], row["url_sha256"])
                    if key not in seen and in_window(row["first_seen"]):
                        seen.add(key)
                        yield row


def fetch_phishunt():
    """All entries the API has for the window. It lists only what is still online."""
    results = []
    for offset in range(0, MAX_OFFSET + 1, PAGE):
        request = urllib.request.Request(
            f"{API}?since={FIRST[:10]}&limit={PAGE}&offset={offset}",
            headers={"User-Agent": poll_feeds.USER_AGENT})
        with urllib.request.urlopen(request, timeout=60) as response:
            page = json.load(response)["results"]
        results += page
        if len(page) < PAGE:
            return results
        time.sleep(PAUSE_SECONDS)
    raise RuntimeError("the API has more entries than it lets us read")


def new_companies(entries, known):
    """The companies of API entries in the window that are not among the known (host, hash) pairs."""
    companies = []
    seen = set(known)
    for e in entries:
        first_seen = poll_feeds.timestamp(e["first_seen"])
        key = (poll_feeds.host_of(e["url"]), poll_feeds.url_digest(e["url"]))
        if first_seen and in_window(first_seen) and key not in seen:
            seen.add(key)
            companies.append(e["company"] or "")
    return companies


def excluded_words():
    """Words that are no brand in a title: keywords, ordinary words, suppressed whole words."""
    config = ROOT / "config"
    return (set((config / "keywords.txt").read_text().split())
            | set((config / "ordinary-words-v2.txt").read_text().split())
            | {line.split()[0] for line in (config / "stopwords-v2.txt").read_text().splitlines()
               if line.endswith(" EXACT_WORD")})


def git(*args, cwd=ROOT):
    return subprocess.run(["git", *args], cwd=cwd, check=True, capture_output=True,
                          text=True).stdout.strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--feeds-public", type=Path, required=True, help="clone with the data branch")
    parser.add_argument("--public-commit", required=True)
    parser.add_argument("--feeds-private", type=Path, required=True, help="clone of firstcert-feeds")
    parser.add_argument("--private-commit", required=True)
    parser.add_argument("--out", type=Path, default=OUT)
    parser.add_argument("--counts", action="store_true", help="print the 30 most frequent labels")
    args = parser.parse_args()

    brands = json.loads((ROOT / "data/watchlist/watchlist-v1.json").read_text())["brands"]
    ranks = {b["label"]: b["tranco_rank"] for b in brands}
    with (OUT / "brand_aliases.csv").open(newline="", encoding="utf-8") as f:
        aliases = Aliases(csv.DictReader(f), ranks)
    excluded = excluded_words()

    stored = list(read_commit(args.feeds_public, args.public_commit, "data/phishunt"))
    known = {(r["host"], r["url_sha256"]) for r in stored}
    companies = [r["company"] for r in stored if r["ct_only"] != "true"]
    from_api = new_companies(fetch_phishunt(), known)
    titles = [r["title"] for r in
              read_commit(args.feeds_private, args.private_commit, "data/phishstats_titles")]

    count = collections.Counter()
    unmapped = collections.Counter()
    for company in companies + from_api:
        label = company_label(company, aliases, ranks)
        count[label] += 1
        if label is None and company:
            unmapped[company] += 1
    companies_mapped = count.total() - count[None]
    del count[None]
    title_labels = [title_label(t, aliases, ranks, excluded) for t in titles]
    titles_mapped = sum(label is not None for label in title_labels)
    count.update(label for label in title_labels if label)
    labels = sorted(count, key=lambda b: (-count[b], ranks[b]))[:SIZE]

    now = datetime.now(timezone.utc)
    sha = git("rev-parse", "HEAD")
    dirty = "-dirty" if git("status", "--porcelain", "--untracked-files=no") else ""
    run = (f"# generated_at: {now:%Y-%m-%dT%H:%M:%SZ}\n# env: local\n# git_sha: {sha}{dirty}\n"
           f"# run_id: {now:%Y%m%dT%H%M%SZ}-{sha[:6]}\n")
    commits = (f"# feeds: data branch at {git('rev-parse', args.public_commit, cwd=args.feeds_public)},"
               f" firstcert-feeds at {git('rev-parse', args.private_commit, cwd=args.feeds_private)}\n")
    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / "top500-v1.txt").write_text(
        f"# brands: {len(labels)}\n"
        "# The name says 500 because the rule takes at most 500; there were no more.\n"
        "# rule: watchlist labels by how often they were the target of phishing first seen from\n"
        "#   2026-12-14 to 2026-12-31 (UTC), the most frequent first, then by Tranco rank\n"
        "#   (docs/eval_rules.md, scripts/build_top500.py, brand_aliases.csv)\n"
        f"# phishunt companies: {len(companies)} rows of the data branch, {len(from_api)} more from"
        f" the API, {companies_mapped} mapped\n"
        f"# PhishStats titles: {len(titles)} rows, {sum(not t.strip() for t in titles)} of them"
        f" empty, {titles_mapped} mapped\n"
        + commits + run + "".join(b + "\n" for b in labels), encoding="utf-8")
    (args.out / "unmapped.txt").write_text(
        "# Companies of phishunt without a watchlist label, with the number of rows. Most are too\n"
        "# short: the watchlist has no label under 5 characters.\n"
        + run + "".join(f"{c}\t{n}\n" for c, n in sorted(unmapped.items(), key=lambda x: (-x[1], x[0]))),
        encoding="utf-8")
    print(f"brands {len(labels)}, companies {companies_mapped} of {len(companies) + len(from_api)},"
          f" titles {titles_mapped} of {len(titles)}")
    if args.counts:
        for label in labels[:30]:
            print(count[label], label)


if __name__ == "__main__":
    main()
