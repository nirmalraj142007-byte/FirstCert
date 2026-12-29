#!/usr/bin/env python3
"""Trains scorer v3, a linear model over hashed features of a name.

    build/results-venv/bin/python scripts/scorer_v3.py --data build/scorer-v3 --final

The rules are those of amendment 4 in docs/DECISIONS.md; every number of them is a constant below.
Java computes the features (`firstcert dataset pieces`) and adds up the weights; this script only
chooses the training data and fits. scripts/rehearse.py uses the same functions. Everything in
--data is private (hosts of restricted feeds). What is written to config/ holds hashes and weights
only, of features that at least 10 listed or 200 unlisted domains have.
"""

import argparse
import collections
import datetime
import hashlib
import heapq
import json
import os
import secrets
import shutil
import subprocess
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent.parent
FIRSTCERT = ROOT / "app/build/install/firstcert/bin/firstcert"
INDEX = ROOT / "build/index/watchlist-v1.fcix"

# The numbers of amendment 4, set before any result: never change them.
FIRST_LISTING = "2025-12-01T00:00:00Z"
FINAL_END = "2026-12-29T00:00:00Z"
MAIN_GROUP = ("OPENPHISH", "PHISHUNT", "PHISHTANK", "PHISHSTATS")
HALF_LIFE_DAYS = 45
SITES_OF_A_HOSTER = 1_000
NEGATIVES = 2_000_000
NAMES_OF_A_DOMAIN = 20
SEED = 20261229
MIN_POSITIVE = 10
MIN_NEGATIVE = 200
ALPHA = 1e-6
PASSES = 8
VALUE = 1 / 8
FIRST_FLOOR = 0.10

# PieceFeatures.Kind
KINDS = ("piece", "subdomain_piece", "subdomain_label", "suffix", "shape", "shape_and_suffix",
         "brand")
KIND_SHIFT = 29

DAY = 86_400_000
BLOCK = 20_000_000  # features worked on at once, to keep the memory low

Listed = collections.namedtuple("Listed", "tranco hosting listings")  # listings: host, feed, time, worst
Training = collections.namedtuple("Training", "names positives weights counts")


def millis(time):
    return int(datetime.datetime.fromisoformat(time).timestamp() * 1000)


def suffix_of(domain):
    return domain.split(".", 1)[1]


def draw(text):
    """The order of a random draw that does not depend on the order of the input."""
    return hashlib.sha256(f"{SEED}:{text}".encode()).digest()


def read_listings(path):
    """Every listed domain, from `dataset listing-table`."""
    out = {}
    with path.open() as f:
        for line in f:
            domain, host, feed, time, worst, tranco, hosting = line.rstrip("\n").split("\t")
            if domain not in out:
                out[domain] = Listed(tranco == "1", hosting == "1", [])
            out[domain].listings.append((host, feed, int(time), int(worst)))
    return out


def read_domains(paths):
    """Domain to whether it is on shared hosting, from `dataset domains`."""
    out = {}
    for path in paths:
        with path.open() as f:
            for line in f:
                domain, _, hosting = line.rstrip("\n").split("\t")
                out[domain] = hosting == "1"
    return out


def hosters(domains):
    """The hosting suffixes whose sites get certificates of their own."""
    sites = collections.Counter(suffix_of(d) for d, hosting in domains.items() if hosting)
    return {s for s, n in sites.items() if n >= SITES_OF_A_HOSTER}


def positives(listed, end, usable, excluded):
    """Domain to its weight and hosts, for those first listed before the end of the training."""
    out = {}
    start = millis(FIRST_LISTING)
    for domain, d in listed.items():
        first = min(time for _, _, time, _ in d.listings)
        hosts = {host for host, feed, time, _ in d.listings if feed in MAIN_GROUP and time < end}
        if (d.tranco or not start <= first < end or not hosts or domain in excluded
                or (d.hosting and suffix_of(domain) not in usable)):
            continue
        out[domain] = 0.5 ** ((end - first) / DAY / HALF_LIFE_DAYS), hosts
    return out


def negatives(domains, listed, usable, excluded):
    """Unlisted domains of the training slices, at most NEGATIVES."""
    found = [d for d, hosting in domains.items() if d not in listed and d not in excluded
             and (not hosting or suffix_of(d) in usable)]
    if len(found) > NEGATIVES:
        found = heapq.nsmallest(NEGATIVES, found, key=draw)
    return set(found)


def by_domain(path):
    """The names of every domain of a sorted names file."""
    domain, names = None, []
    with path.open() as f:
        for line in f:
            d, name = line.rstrip("\n").split("\t")
            if d != domain:
                if names:
                    yield domain, names
                domain, names = d, []
            names.append(name)
    if names:
        yield domain, names


def some(names):
    return names if len(names) <= NAMES_OF_A_DOMAIN else heapq.nsmallest(NAMES_OF_A_DOMAIN, names, key=draw)


def write_names(chosen, unlisted, slice_names, out):
    """The training names, positives first; the names of a domain are next to each other.

    Returns the weight of every domain, the number of positives and how many names each has.
    """
    weights, counts = [], []
    with out.open("w") as f:
        for domain in sorted(chosen):
            weight, hosts = chosen[domain]
            names = some(sorted(hosts))
            f.writelines(f"{domain}\t{n}\n" for n in names)
            weights.append(weight)
            counts.append(len(names))
        for domain, names in by_domain(slice_names):
            if domain in unlisted:
                names = some(names)
                f.writelines(f"{domain}\t{n}\n" for n in names)
                weights.append(1.0)
                counts.append(len(names))
    if len(weights) != len(chosen) + len(unlisted):
        raise ValueError("a domain without names")
    return Training(out, len(chosen), np.array(weights), np.array(counts, np.int64))


def java(*args):
    out = subprocess.run([str(FIRSTCERT), "dataset", *map(str, args)], check=True,
                         env=os.environ | {"JAVA_OPTS": "-Xmx2500m"},
                         stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    return out.stdout.strip()


def blocks(ends):
    """Ranges of rows with about BLOCK features each; ends are the last rows of whole domains."""
    first = 0
    while first < len(ends):
        start = ends[first - 1] if first else 0
        last = max(first + 1, int(np.searchsorted(ends, start + BLOCK, side="right")))
        yield first, last
        first = last


def domains_with(features, rows, domain):
    """How many domains have each feature: the features in ascending order, and the numbers.

    rows: number of features of every row; domain: number of the domain of every row, ascending.
    """
    ends = np.cumsum(rows)
    last = np.flatnonzero(np.r_[domain[1:] != domain[:-1], True])  # last row of every domain
    found, seen = [], []
    for a, b in blocks(ends[last]):
        first, end = (last[a - 1] + 1 if a else 0), last[b - 1] + 1
        f = np.asarray(features[ends[first] - rows[first]:ends[end - 1]])
        pairs = np.repeat(domain[first:end] - domain[first], rows[first:end]).astype(np.int64)
        pairs = pairs << 32 | (f.astype(np.int64) + 2**31)
        pairs.sort()
        pairs = pairs[np.r_[True, pairs[1:] != pairs[:-1]]] & 0xFFFFFFFF
        pairs.sort()
        starts = np.flatnonzero(np.r_[True, pairs[1:] != pairs[:-1]])
        found.append(pairs[starts])
        seen.append(np.diff(np.r_[starts, len(pairs)]))
    if not found:
        return np.empty(0, np.int32), np.empty(0, np.int64)
    values, numbers = np.concatenate(found), np.concatenate(seen)
    order = np.argsort(values, kind="stable")
    values, numbers = values[order], numbers[order]
    starts = np.flatnonzero(np.r_[True, values[1:] != values[:-1]])
    return (values[starts] - 2**31).astype(np.int32), np.add.reduceat(numbers, starts)


def kept_features(features, rows, domain, positive_rows):
    """The features that enough domains have to get a weight, in ascending order."""
    split = int(rows[:positive_rows].sum())
    p, np_ = domains_with(features[:split], rows[:positive_rows], domain[:positive_rows])
    n, nn = domains_with(features[split:], rows[positive_rows:], domain[positive_rows:])
    return np.union1d(p[np_ >= MIN_POSITIVE], n[nn >= MIN_NEGATIVE])


def columns(features, rows, kept):
    """The kept features of every row as column numbers, and where each row starts."""
    out, sizes = [], []
    ends = np.cumsum(rows)
    for a, b in blocks(ends):
        f = np.asarray(features[ends[a] - rows[a]:ends[b - 1]])
        at = np.searchsorted(kept, f).astype(np.int32)
        at[at == len(kept)] = 0
        there = kept[at] == f
        out.append(at[there])
        row = np.repeat(np.arange(b - a, dtype=np.int32), rows[a:b])
        sizes.append(np.bincount(row[there], minlength=b - a))
    return np.concatenate(out), np.r_[0, np.cumsum(np.concatenate(sizes))]


def kind_of(features):
    return features.view(np.uint32) >> KIND_SHIFT


class Data:
    """The training data as a sparse matrix, with the features of names that Java computed."""

    def __init__(self, training, pieces):
        import scipy.sparse
        rows = np.fromfile(f"{pieces}.counts", "<i4")
        features = np.memmap(pieces, "<i4", mode="r")
        if len(rows) != training.counts.sum() or rows.sum() != len(features):
            raise ValueError("the features do not belong to these names")
        domain = np.repeat(np.arange(len(training.counts), dtype=np.int32), training.counts)
        self.used = rows > 0  # not the names that repeat the features of another one
        rows, domain = rows[self.used].astype(np.int64), domain[self.used]
        self.domain = domain
        self.positive_rows = int((domain < training.positives).sum())
        self.features = kept_features(features, rows, domain, self.positive_rows)
        indices, starts = columns(features, rows, self.features)
        self.x = scipy.sparse.csr_matrix(
            (np.full(len(indices), VALUE, np.float32), indices, starts),
            shape=(len(rows), len(self.features)), copy=False)
        self.y = domain < training.positives
        names = np.bincount(domain, minlength=len(training.counts))
        self.weight = (training.weights / np.maximum(names, 1))[domain]
        both = [self.weight[self.y].sum(), self.weight[~self.y].sum()]
        self.prior = float(np.log(both[0] / both[1]))
        self.totals = {
            "positive_domains": int(training.positives),
            "negative_domains": int(len(training.counts) - training.positives),
            "names": int(len(rows)),
            "weight_of_the_positives": round(float(both[0]), 1),
            "features_with_a_weight": {k: int(n) for k, n in zip(
                KINDS, np.bincount(kind_of(self.features), minlength=len(KINDS)))},
        }

    def without_brands(self):
        """Takes the brand features out for good; a value of 0 has no effect on the fit."""
        brand = kind_of(self.features) == KINDS.index("brand")
        for a in range(0, len(self.x.indices), BLOCK):
            part = slice(a, a + BLOCK)
            self.x.data[part][brand[self.x.indices[part]]] = 0


def fit(data):
    """The weight of every feature and the constant, both to be added up."""
    from sklearn.linear_model import SGDClassifier
    model = SGDClassifier(loss="log_loss", penalty="l2", alpha=ALPHA, average=True,
                          max_iter=PASSES, tol=None, shuffle=True, random_state=SEED)
    model.fit(data.x, data.y.astype(np.int8), sample_weight=data.weight.astype(np.float32))
    weights = (model.coef_[0] * VALUE).astype(np.float32)
    return weights, float(model.intercept_[0]) - data.prior


def write_config(folder, name, features, weights, base):
    """<name>.json, its weights file, and the word lists of v2 if they are not there."""
    config = json.loads((ROOT / "config/scorer-v2.json").read_text())
    lists = {k: config[k] for k in ("keywordsFile", "stopwordsFile", "ordinaryWordsFile",
                                    "serviceLabelsFile", "approxMinBrandLength")}
    folder.mkdir(parents=True, exist_ok=True)
    for file in lists.values():
        if isinstance(file, str) and not (folder / file).exists():
            shutil.copy(ROOT / "config" / file, folder / file)
    used = weights != 0
    table = np.empty(int(used.sum()), [("feature", ">i4"), ("weight", ">f4")])
    table["feature"], table["weight"] = features[used], weights[used]
    (folder / f"{name}.weights").write_bytes(table.tobytes())
    path = folder / f"{name}.json"
    path.write_text(json.dumps({
        "model": "hashed-linear", "base": round(base, 4), "weightsFile": f"{name}.weights",
        **lists, "scoreFloor": FIRST_FLOOR}, indent=2) + "\n")
    return path


def largest_difference(data, training, weights, base, config, work):
    """Between the scores that Python and Java give the positives, which must be the same."""
    head = work / "check.tsv"
    lines = int(training.counts[:training.positives].sum())
    with training.names.open() as f, head.open("w") as out:
        for _ in range(lines):
            out.write(f.readline())
    java("scores", "--index", INDEX, "--scorer", config, "--names", head, "--out", work / "check.out")
    with head.open() as f:
        domains = list(dict.fromkeys(line.split("\t")[0] for line in f))
    x = data.x[:data.positive_rows]
    own = np.maximum(0, (x @ weights.astype(float)) / VALUE + round(base, 4))
    best = np.zeros(training.positives)
    np.maximum.at(best, data.domain[:data.positive_rows], own)
    given = dict(line.split("\t")[:2] for line in (work / "check.out").read_text().splitlines())
    return max(abs(best[i] - float(given.get(d, 0))) for i, d in enumerate(domains))


def prepare(data, listed, slices, end, excluded, work):
    """Chooses the training data, lets Java compute the features and reads them."""
    work.mkdir(parents=True, exist_ok=True)
    domains = read_domains([data / f"domains-{s}.tsv" for s in slices])
    usable = hosters(domains)
    chosen = positives(listed, end, usable, excluded)
    unlisted = negatives(domains, listed, usable, excluded)
    names = data / f"names-{slices[0]}.tsv"
    if len(slices) > 1:
        names = work / "names.tsv"
        subprocess.run(["sort", "-u", "-m", "-o", names, *(data / f"names-{s}.tsv" for s in slices)],
                       check=True, env=os.environ | {"LC_ALL": "C"})
    training = write_names(chosen, unlisted, names, work / "train.tsv")
    by_feed = collections.Counter(f for d in chosen for f in {
        feed for _, feed, time, _ in listed[d].listings if feed in MAIN_GROUP and time < end})
    totals = {"training_slices": slices, "hosting_suffixes_used": len(usable),
              "positives_on_hosting": sum(listed[d].hosting for d in chosen),
              "positives_by_feed": dict(sorted(by_feed.items()))}
    del domains, unlisted, chosen
    java("pieces", "--index", INDEX, "--names", training.names, "--out", work / "pieces.bin")
    return training, Data(training, work / "pieces.bin"), totals


def git(*args):
    return subprocess.run(["git", "-C", str(ROOT), *args], capture_output=True, text=True,
                          check=True).stdout.strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--data", type=Path, required=True)
    parser.add_argument("--final", action="store_true", required=True,
                        help="train on every listing so far and both slices, and write config/")
    args = parser.parse_args()
    now = datetime.datetime.now(datetime.timezone.utc)
    run_id = f"{now:%Y%m%dT%H%M%SZ}-{secrets.token_hex(3)}"
    dirty = "-dirty" if git("status", "--porcelain", "--untracked-files=no") else ""
    sha = git("rev-parse", "HEAD") + dirty
    listed = read_listings(args.data / "listings.tsv")
    work = args.data / "final"
    training, data, totals = prepare(
        args.data, listed, ["20261210", "20261226"], millis(FINAL_END), set(), work)
    weights, base = fit(data)
    path = write_config(ROOT / "config", "scorer-v3", data.features, weights, base)
    difference = largest_difference(data, training, weights, base, path, work)
    print(totals, data.totals, "largest difference to Java", difference)
    if difference > 1e-3:
        raise SystemExit("Python and Java give different scores")
    out = ROOT / "results/raw/scorer_training"
    result = out / f"{run_id}.json"
    result.write_text(json.dumps({
        "kind": "scorer_training", "run_id": run_id, "env": os.environ.get("FC_ENV", "local"),
        "git_sha": sha, "scorer": "v3", "training": totals | data.totals,
        "base": round(base, 4),
        "weights_sha256": hashlib.sha256((ROOT / "config/scorer-v3.weights").read_bytes()).hexdigest(),
        "largest_difference_to_java": difference}, indent=2) + "\n")
    print("results", result)


if __name__ == "__main__":
    main()
