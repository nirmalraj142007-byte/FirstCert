#!/usr/bin/env python3
"""Trains scorer v2, a logistic regression over features of a name, and writes config/scorer-v2.json.

    build/results-venv/bin/python scripts/train_scorer.py --features build/scorer-v2/features.bin

The rules are those of amendment 3 in docs/DECISIONS.md; every number of them is a constant below.
Input is what `firstcert dataset features` writes. It is private (hashes of restricted hosts); the
output holds weights and totals only, and a brand or suffix gets a weight of its own only from
MIN_OWN listings on. The same input gives the same output.
"""

import argparse
import datetime
import hashlib
import itertools
import json
import multiprocessing
import os
import secrets
import subprocess
from pathlib import Path

os.environ.setdefault("OPENBLAS_NUM_THREADS", "2")
import numpy as np  # noqa: E402  (the number of threads is read on import)

ROOT = Path(__file__).resolve().parent.parent

# The numbers of amendment 3, set before any result: never change them.
PARTS = 5
ROUNDS = 5
SMOOTHING = (1, 5, 20)
PENALTIES = (0.1, 1, 10)
MIN_OWN = 10
FREE_WORD = 5
CUT_IN_SLICE = 125
FIRST_FLOOR = 0.10

# As FeatureFile.java writes them.
RECORD = np.dtype([
    ("domain", "<u8"), ("brand", "<i4"), ("suffix", "<i4"), ("cls", "u1"), ("place", "u1"),
    ("keyword", "u1"), ("digits", "u1"), ("hyphens", "u1"), ("length", "u1"),
    ("suppressed", "u1"), ("listed", "u1")])
CLASSES = ("EXACT_WORD", "EXACT_INSIDE", "TYPO", "APPROX")
PLACES = ("WHOLE", "PART", "SUBDOMAIN")
MAX_DIGITS = 4
MAX_HYPHENS = 3
LENGTH_UP_TO = (6, 9, 12, 16, 21, 30)

# Columns of the regression: two weights by table, the steps, and last the constant.
WIDTHS = (("brand", 1), ("suffix", 1), ("cls", 4), ("place", 3), ("keyword", 1),
          ("digits", MAX_DIGITS + 1), ("hyphens", MAX_HYPHENS + 1),
          ("length", len(LENGTH_UP_TO) + 1), ("constant", 1))
STARTS = dict(zip([n for n, _ in WIDTHS], itertools.accumulate([0] + [w for _, w in WIDTHS])))
COLUMNS = sum(w for _, w in WIDTHS)


def distinct(values):
    """np.unique for integers; its hash table is many times slower here."""
    v = np.sort(values)
    return v[np.r_[np.ones(min(1, len(v)), bool), v[1:] != v[:-1]]]


class Data:
    """The different matches, sorted by domain, with positives first inside no order."""

    def __init__(self, records, brands, suffixes):
        r = np.unique(records)
        if len(r) and r["cls"].max() >= len(CLASSES):
            raise ValueError("unknown match class")
        order = np.lexsort((r["domain"], r["listed"]))
        self.rows = r = r[order]
        self.brands, self.suffixes = brands, suffixes
        # The slice's listed domains are left out, so no domain is on both sides.
        new = np.ones(len(r), bool)
        new[1:] = r["domain"][1:] != r["domain"][:-1]
        self.start = np.flatnonzero(new)
        self.of = np.cumsum(new) - 1
        first = r[self.start]
        self.listed = first["listed"] == 1
        self.part = (first["domain"] % PARTS).astype(int)
        self.inner = (first["domain"] // PARTS % PARTS).astype(int)
        self.steps = np.column_stack([
            r["cls"], r["place"], r["keyword"], np.minimum(r["digits"], MAX_DIGITS),
            np.minimum(r["hyphens"], MAX_HYPHENS),
            np.searchsorted(LENGTH_UP_TO, r["length"], side="left")]).astype(int)

    def freed_brands(self, domains):
        """Brands whose whole-word matches are not suppressed any more."""
        r = self.rows
        rows = domains[self.of] & self.listed[self.of] & (r["cls"] == 0)
        pairs = np.unique(np.column_stack([self.of[rows], r["brand"][rows]]), axis=0)
        return np.bincount(pairs[:, 1], minlength=self.brands) >= FREE_WORD

    def usable(self, freed):
        """Rows that count when these brands are freed."""
        return (self.rows["suppressed"] == 0) | freed[self.rows["brand"]]

    def table(self, field, rows, smoothing):
        """The weight of every value of a field, and which ones have their own."""
        size = self.brands if field == "brand" else self.suffixes
        key = self.of[rows].astype(np.int64) * size + self.rows[field][rows]
        pairs = distinct(key)
        listed = self.listed[pairs // size]
        value = pairs % size
        found = np.bincount(value[listed], minlength=size).astype(float)
        seen = np.bincount(value[~listed], minlength=size).astype(float)
        domains = distinct(self.of[rows])
        ratio = self.listed[domains].sum() / (~self.listed[domains]).sum()
        own = found >= MIN_OWN
        found[~own], seen[~own] = found[~own].sum(), seen[~own].sum()
        weight = np.log((found + smoothing) / (seen + smoothing / ratio)) - np.log(ratio)
        return weight, own


def matrix(data, rows, brand, suffix):
    """One line per row: the two table weights, a 1 for each step and for the constant."""
    x = np.zeros((len(rows), COLUMNS), np.float32)
    x[:, 0], x[:, 1], x[:, -1] = brand, suffix, 1
    steps = data.steps[rows]
    at = np.arange(len(rows))
    for i, name in enumerate(("cls", "place", "keyword", "digits", "hyphens", "length")):
        if name == "keyword":
            x[:, STARTS[name]] = steps[:, i]
        else:
            x[at, STARTS[name] + steps[:, i]] = 1
    return x


def regression(x, y, weight, penalty, w):
    """Newton's method for the penalised log-likelihood, from w."""
    ridge = np.full(COLUMNS, float(penalty))
    ridge[-1] = 1e-9  # the constant has no penalty; the steps alone would leave it undefined

    def loss(w):
        z = (x @ w.astype(np.float32)).astype(float)
        return (weight * (np.logaddexp(0, z) - y * z)).sum() + 0.5 * (ridge * w * w).sum(), z

    value, z = loss(w)
    for _ in range(50):
        p = 1 / (1 + np.exp(-z))
        gradient = x.T @ (weight * (p - y)).astype(np.float32) + ridge * w
        h = (weight * p * (1 - p)).astype(np.float32)
        hessian = (x.T @ (x * h[:, None])).astype(float) + np.diag(ridge)
        step = np.linalg.solve(hessian, gradient)
        size = 1.0
        while True:
            new, new_z = loss(w - size * step)
            if new <= value + 1e-9 * abs(value) or size < 1e-4:
                break
            size /= 2
        done = value - new <= 1e-7 * abs(value)
        w, value, z = w - size * step, new, new_z
        if done:
            break
    return w


def best_rows(domain, score):
    """Position of the highest score of each domain; domain is sorted."""
    start = np.flatnonzero(np.r_[True, domain[1:] != domain[:-1]])
    highest = np.maximum.reduceat(score, start)
    lengths = np.diff(np.r_[start, len(domain)])
    at = np.flatnonzero(score == np.repeat(highest, lengths))
    return at[np.unique(domain[at], return_index=True)[1]]


class Model:
    """Fitted on the domains of a mask."""

    def __init__(self, data, domains, smoothing, penalty):
        self.data = data
        self.freed = data.freed_brands(domains)
        usable = data.usable(self.freed) & domains[data.of]
        rows = np.flatnonzero(usable)
        of = data.of[rows]
        # Weights that a domain helped to count would look better than they are.
        brand, suffix = np.empty(len(rows)), np.empty(len(rows))
        for part in range(PARTS):
            own = data.inner[of] == part
            others = rows[~own]
            for field, out in (("brand", brand), ("suffix", suffix)):
                out[own] = data.table(field, others, smoothing)[0][data.rows[field][rows[own]]]
        x = matrix(data, rows, brand, suffix)
        y = data.listed[of].astype(float)
        # First round: the matches of a domain share its weight.
        w = regression(x, y, 1 / np.bincount(of)[of], penalty, np.zeros(COLUMNS))
        for _ in range(ROUNDS):
            best = best_rows(of, x @ w.astype(np.float32))
            w = regression(x[best], y[best], np.ones(len(best)), penalty, w)
        self.w = w
        fitted = distinct(of)
        self.positives = int(data.listed[fitted].sum())
        self.negatives = len(fitted) - self.positives
        self.brand, self.own_brand = data.table("brand", rows, smoothing)
        self.suffix, self.own_suffix = data.table("suffix", rows, smoothing)

    def scores(self, domains):
        """The best score of each domain of a mask, NaN without a match that counts."""
        data = self.data
        rows = np.flatnonzero(data.usable(self.freed) & domains[data.of])
        r = data.rows[rows]
        z = matrix(data, rows, self.brand[r["brand"]], self.suffix[r["suffix"]]) @ self.w
        out = np.full(len(data.start), -np.inf)
        np.maximum.at(out, data.of[rows], z)
        out[np.isinf(out)] = np.nan
        return out


DATA = None  # set before the workers start, which inherit it


def left_out(task):
    """How many positives of one part reach its cut, trained on the other parts."""
    smoothing, penalty, part = task
    test = DATA.part == part
    score = Model(DATA, ~test, smoothing, penalty).scores(test)
    negatives = np.sort(score[~DATA.listed & ~np.isnan(score)])[::-1]
    cut = negatives[CUT_IN_SLICE // PARTS - 1]
    return int((score[DATA.listed & ~np.isnan(score)] >= cut).sum())


def choose(data, workers):
    """Cross-validation: the hits of every setting, and the best one."""
    global DATA
    DATA = data
    settings = list(itertools.product(SMOOTHING, PENALTIES))
    tasks = [(k, p, part) for k, p in settings for part in range(PARTS)]
    with multiprocessing.get_context("fork").Pool(workers) as pool:
        hits = pool.map(left_out, tasks, chunksize=1)
    table = [{"smoothing": k, "penalty": p, "caught_by_part": hits[i * PARTS:(i + 1) * PARTS],
              "caught": sum(hits[i * PARTS:(i + 1) * PARTS])}
             for i, (k, p) in enumerate(settings)]
    best = max(table, key=lambda t: (t["caught"], t["smoothing"], t["penalty"]))
    return table, best


def configuration(model, labels, suffixes, lists):
    """What Java adds up. A step no training name has stays at 0 by the penalty."""
    w = model.w

    def rounded(v):
        return round(float(v), 4) + 0.0  # no -0.0

    def steps(name):
        width = dict(WIDTHS)[name]
        return [rounded(v) for v in w[STARTS[name]:STARTS[name] + width]]

    def table(weights, own, names, factor):
        items = sorted((names[i], rounded(factor * weights[i])) for i in np.flatnonzero(own))
        others = weights[~own]
        return dict(items), rounded(factor * others[0]) if len(others) else 0.0

    brands, other_brands = table(model.brand, model.own_brand, labels, w[0])
    tlds, other_tlds = table(model.suffix, model.own_suffix, suffixes, w[1])
    return {
        "model": "logistic-regression",
        "base": rounded(w[-1] - np.log(model.positives / model.negatives)),
        "matchClass": dict(zip(CLASSES, steps("cls"))),
        "place": dict(zip(PLACES, steps("place"))),
        "keyword": steps("keyword")[0],
        "digits": steps("digits"),
        "hyphens": steps("hyphens"),
        "labelLength": {"upTo": list(LENGTH_UP_TO), "weights": steps("length")},
        "otherBrands": other_brands,
        "brands": brands,
        "otherSuffixes": other_tlds,
        "suffixes": tlds,
        "keywordsFile": lists["keywordsFile"],
        "serviceLabelsFile": "service-labels.txt",
        "stopwordsFile": "stopwords-v3.txt",
        "ordinaryWordsFile": lists["ordinaryWordsFile"],
        "approxMinBrandLength": lists["approxMinBrandLength"],
        "scoreFloor": FIRST_FLOOR,
    }


def git(*args):
    return subprocess.run(["git", "-C", str(ROOT), *args], capture_output=True, text=True,
                          check=True).stdout.strip()


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--features", type=Path, required=True)
    parser.add_argument("--positives", type=int, required=True,
                        help="number of training positives, also those without a match")
    parser.add_argument("--config", type=Path, default=ROOT / "config")
    parser.add_argument("--watchlist", type=Path,
                        default=ROOT / "data/watchlist/watchlist-v1.json")
    parser.add_argument("--out", type=Path, default=ROOT / "results/raw/scorer_training")
    parser.add_argument("--workers", type=int, default=5)
    args = parser.parse_args()
    now = datetime.datetime.now(datetime.timezone.utc)
    run_id = f"{now:%Y%m%dT%H%M%SZ}-{secrets.token_hex(3)}"
    dirty = "-dirty" if git("status", "--porcelain", "--untracked-files=no") else ""
    sha = git("rev-parse", "HEAD") + dirty

    labels = [b["label"] for b in json.loads(args.watchlist.read_text())["brands"]]
    suffixes = Path(f"{args.features}.suffixes").read_text().split("\n")[:-1]
    data = Data(np.fromfile(args.features, RECORD), len(labels), len(suffixes))
    table, best = choose(data, args.workers)
    for t in table:
        print("k", t["smoothing"], "penalty", t["penalty"], "caught", t["caught"],
              "of", args.positives, t["caught_by_part"], "(chosen)" if t is best else "")

    model = Model(data, np.ones(len(data.start), bool), best["smoothing"], best["penalty"])
    lists = json.loads((args.config / "scorer-v1.json").read_text())
    config = configuration(model, labels, suffixes, lists)
    (args.config / "scorer-v2.json").write_text(json.dumps(config, indent=2) + "\n")
    freed = {labels[i] for i in np.flatnonzero(model.freed)}
    before = (args.config / lists["stopwordsFile"]).read_text().splitlines()
    after = [s for s in before
             if not (s.endswith(" EXACT_WORD") and s.split(" ")[0] in freed)]
    (args.config / "stopwords-v3.txt").write_text("".join(s + "\n" for s in after))
    print("whole-word stopwords freed:", len(before) - len(after))
    print("own weights:", len(config["brands"]), "brands,", len(config["suffixes"]), "suffixes")

    result = {
        "kind": "scorer_training", "run_id": run_id, "env": os.environ.get("FC_ENV", "local"),
        "git_sha": sha,
        "features_sha256": hashlib.sha256(args.features.read_bytes()).hexdigest(),
        "positives": args.positives,
        "positives_with_a_match_that_counts": model.positives,
        "slice_domains_with_a_match_that_counts": model.negatives,
        "cross_validation": table,
        "chosen": {"smoothing": best["smoothing"], "penalty": best["penalty"]},
        "coefficients": {
            "brand_table": round(float(model.w[0]), 4),
            "suffix_table": round(float(model.w[1]), 4)},
        "stopwords_freed": len(before) - len(after),
        "scorer": config,
    }
    args.out.mkdir(parents=True, exist_ok=True)
    path = args.out / f"{run_id}.json"
    path.write_text(json.dumps(result, indent=2) + "\n")
    print("results", path)


if __name__ == "__main__":
    main()
