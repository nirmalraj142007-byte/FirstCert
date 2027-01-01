#!/usr/bin/env python3
"""Regenerates every summary and chart from the raw outputs under results/raw.

    python3 scripts/regen.py             writes results/jmh_summary.csv, results/charts/scaling.svg
                                         and what the web page reads: results/jmh.json, failure.json
    python3 scripts/regen.py --check     writes to a temporary directory and compares, and
                                         looks for env, git_sha and run_id in every raw file

The same raw files give the same bytes. Needs scripts/requirements.txt (`make results` installs it).
"""

import csv
import json
import re
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RAW = ROOT / "results" / "raw"
SUMMARY = "jmh_summary.csv"
CHART = "charts/scaling.svg"
JMH_JSON = "jmh.json"
FAILURE_JSON = "failure.json"
COLUMNS = [
    "engine", "brands", "ns_per_name", "ci_low", "ci_high", "bytes_per_name",
    "run_id", "env", "git_sha",
]  # fmt: skip
# Engine: label, colour, marker, line style. Two lines nearly coincide, so not colour alone.
ENGINES = {
    "custom": ("FirstCert index", "#257de0", "o", "-"),
    "ahocorasick": ("Aho-Corasick (library)", "#f47230", "s", "--"),
    "naive": ("naive search", "#00b894", "^", "-"),
}


def jmh_rows() -> list:
    rows = []
    for path in sorted((RAW / "jmh").glob("*.json")):
        if path.name.endswith(".env.json"):
            continue
        env = json.loads(path.with_suffix(".env.json").read_text())
        if env["run_id"] != path.stem:
            raise SystemExit(f"{path.name}: env file has run_id {env['run_id']}")
        for r in json.loads(path.read_text()):
            metric = r["primaryMetric"]
            if metric["scoreUnit"] != "ns/op":
                raise SystemExit(f"{path.name}: unit {metric['scoreUnit']}")
            low, high = metric["scoreConfidence"]
            rows.append(
                {
                    "engine": r["params"]["engine"],
                    "brands": int(r["params"]["brands"]),
                    "ns_per_name": f"{metric['score']:.1f}",
                    "ci_low": f"{low:.1f}",
                    "ci_high": f"{high:.1f}",
                    "bytes_per_name": f"{r['secondaryMetrics']['gc.alloc.rate.norm']['score']:.1f}",
                    "run_id": env["run_id"],
                    "env": env["env"],
                    "git_sha": env["git_sha"],
                }
            )
    return sorted(rows, key=lambda r: (r["run_id"], list(ENGINES).index(r["engine"]), r["brands"]))


def write_summary(rows: list, path: Path) -> None:
    with path.open("w", encoding="utf-8", newline="") as f:
        out = csv.DictWriter(f, COLUMNS, lineterminator="\n")
        out.writeheader()
        out.writerows(rows)


def write_chart(rows: list, path: Path) -> None:
    """The newest run only; run ids start with the time."""
    import matplotlib  # here, so that a check without results does not need it

    matplotlib.use("svg")
    import matplotlib.pyplot as plt

    run_id = max(r["run_id"] for r in rows)
    rows = [r for r in rows if r["run_id"] == run_id]
    plt.rcParams.update(
        {
            "svg.hashsalt": "firstcert",  # fixed element ids
            "svg.fonttype": "none",  # text stays text
            "font.family": "DejaVu Sans",  # ships with matplotlib
            "text.color": "#191919",
            "axes.labelcolor": "#666666",
            "xtick.color": "#666666",
            "ytick.color": "#666666",
        }
    )
    fig, ax = plt.subplots(figsize=(8, 5))
    for engine, (label, color, marker, line) in ENGINES.items():
        points = [r for r in rows if r["engine"] == engine]
        x = [r["brands"] for r in points]
        y = [float(r["ns_per_name"]) for r in points]
        # A bar cannot reach zero on a log axis.
        low = [v - max(float(r["ci_low"]), v / 100) for v, r in zip(y, points)]
        high = [float(r["ci_high"]) - v for v, r in zip(y, points)]
        ax.errorbar(
            x, y, yerr=[low, high], label=label, color=color, marker=marker, linestyle=line,
            linewidth=2, markersize=8, markeredgecolor="white", capsize=4, elinewidth=1.5,
        )  # fmt: skip
    ax.set_xscale("log")
    ax.set_yscale("log")
    ax.set_xlabel("brands in the watchlist")
    ax.set_ylabel("ns per name (average, 99.9% confidence interval)")
    ax.grid(True, which="major", color="#e4e4e4", linewidth=0.8)
    ax.set_axisbelow(True)
    ax.spines[["top", "right"]].set_visible(False)
    ax.spines[["left", "bottom"]].set_color("#c8c8c8")
    ax.legend(frameon=False, loc="upper left")
    env = rows[0]["env"]
    fig.suptitle(f"Time to find the brands in one name, by watchlist size ({env})", fontsize=13)
    ax.set_title(f"run {run_id}, commit {rows[0]['git_sha'][:12]}", fontsize=9, color="#666666")
    fig.tight_layout()
    fig.savefig(path, metadata={"Date": None, "Creator": None})
    plt.close(fig)


def origin(doc: dict) -> dict:
    return {key: doc[key] for key in ("run_id", "env", "git_sha")}


def write_json(doc: dict, path: Path) -> None:
    path.write_text(json.dumps(doc, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")


def cell(text: str) -> int | float | str | None:
    for number in (int, float):
        try:
            return number(text)
        except ValueError:
            pass
    return text or None


def write_jmh_json(summary: Path, path: Path) -> None:
    """The summary with whatever columns it has; the page shows them in this order."""
    with summary.open(encoding="utf-8", newline="") as f:
        reader = csv.DictReader(f)
        rows = [{key: cell(value) for key, value in row.items()} for row in reader]
    newest = max(rows, key=lambda r: r["run_id"])
    chart = {"file": Path(CHART).name, "title": "Time per name by watchlist size"} | origin(newest)
    write_json(
        origin(newest) | {"columns": reader.fieldnames, "rows": rows, "charts": [chart]}, path
    )


def write_failure_json(paths: list, path: Path) -> None:
    """All failure tests as they were saved, the oldest first."""
    runs = sorted((json.loads(p.read_text()) for p in paths), key=lambda r: r["run_id"])
    write_json(origin(runs[-1]) | {"runs": runs}, path)


def regenerate(out: Path) -> list:
    """Writes every published file that there are raw results for, and returns their names."""
    written = []
    out.mkdir(parents=True, exist_ok=True)
    raw = RAW / "jmh"
    if raw.is_dir() and any(raw.iterdir()):
        rows = jmh_rows()
        if not rows:
            raise SystemExit("no raw results in results/raw/jmh; run make bench-quick first")
        (out / "charts").mkdir(exist_ok=True)
        write_summary(rows, out / SUMMARY)
        write_chart(rows, out / CHART)
        write_jmh_json(out / SUMMARY, out / JMH_JSON)
        written += [SUMMARY, CHART, JMH_JSON]
    failures = sorted((RAW / "failure").glob("*.json"))
    if failures:
        write_failure_json(failures, out / FAILURE_JSON)
        written.append(FAILURE_JSON)
    return written


def check_provenance() -> None:
    """Every JSON file under results/raw says which run, environment and commit it is from."""
    for path in sorted(RAW.rglob("*.json")):
        # What JMH writes has a file of its own for these, which jmh_rows reads.
        if path.parent == RAW / "jmh" and not path.name.endswith(".env.json"):
            continue
        name = path.relative_to(RAW)
        doc = json.loads(path.read_text())
        if not isinstance(doc, dict):
            raise SystemExit(f"{name}: not a JSON object")
        if doc.get("env") not in ("aws", "local"):
            raise SystemExit(f"{name}: env is {doc.get('env')}")
        if not re.fullmatch(r"[0-9a-f]{40}", str(doc.get("git_sha"))):
            raise SystemExit(f"{name}: git_sha is {doc.get('git_sha')}, not a clean commit")
        if not doc.get("run_id") or doc["run_id"] not in path.name:
            raise SystemExit(f"{name}: run_id is {doc.get('run_id')}")


def check() -> None:
    check_provenance()
    results = ROOT / "results"
    with tempfile.TemporaryDirectory() as tmp:
        names = regenerate(Path(tmp))
        different = [
            name
            for name in names
            if not (results / name).is_file()
            or (results / name).read_bytes() != (Path(tmp) / name).read_bytes()
        ]
    if different:
        raise SystemExit(f"differ from the raw outputs: {', '.join(different)}; run make results")
    # The image publishes all of these, so none may come from anywhere else.
    published = [*results.glob("*.json"), *(results / "charts").glob("*")]
    unknown = sorted({str(p.relative_to(results)) for p in published} - set(names))
    if unknown:
        raise SystemExit(f"not made from raw outputs: {', '.join(unknown)}")
    if not names:
        print("no results yet")
        return
    print("results are up to date with results/raw")


if __name__ == "__main__":
    if sys.argv[1:] == ["--check"]:
        check()
    else:
        if not regenerate(ROOT / "results"):
            raise SystemExit("no raw results yet; run make bench-quick first")
