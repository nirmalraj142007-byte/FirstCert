#!/usr/bin/env python3
"""Regenerates every summary and chart from the raw outputs under results/raw.

    python3 scripts/regen.py             writes results/jmh_summary.csv, jol.csv, jfr_fix.csv and
                                         predictions.csv, failure.csv, scaleout.csv, the charts,
                                         and JSON for the web page (jmh, jol, predictions, failure)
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
PATHS_CHART = "charts/paths.svg"
JMH_JSON = "jmh.json"
JOL = "jol.csv"
JOL_JSON = "jol.json"
JFR_FIX = "jfr_fix.csv"
PREDICTIONS = "predictions.csv"
PREDICTIONS_JSON = "predictions.json"
FAILURE_JSON = "failure.json"
FAILURE = "failure.csv"
SCALEOUT = "scaleout.csv"
ORIGIN = ["run_id", "env", "git_sha"]
# brands: asked for; actual_brands: what the list has; per: what is measured, a name or a log entry;
# sample: how many of them; median_ns: over the names of the sample, where it was measured.
COLUMNS = [
    "path", "engine", "brands", "actual_brands", "per", "sample", "ns", "ci_low", "ci_high",
    "per_second", "median_ns", "bytes", "note", *ORIGIN,
]  # fmt: skip
# Engine: label, colour, marker, line style. Two lines nearly coincide, so not colour alone.
ENGINES = {
    "custom": ("FirstCert index", "#257de0", "o", "-"),
    "ahocorasick": ("Aho-Corasick (library)", "#f47230", "s", "--"),
    "naive": ("naive search", "#00b894", "^", "-"),
}
# Each path contains the one before it; full is the work on a whole log entry.
PATHS = {
    "exact": ("exact", "#257de0", "o", "-"),
    "typo": ("exact + typo", "#f47230", "s", "--"),
    "approx": ("exact + typo + approximate", "#00b894", "^", "-"),
    "full": ("whole pipeline, per log entry", "#f2a600", "D", "-."),
}


def jmh_row(path: str, engine: str, brands: int, env: dict) -> dict:
    """A row without numbers."""
    return dict.fromkeys(COLUMNS, "") | {
        "path": path, "engine": engine, "brands": brands, **{key: env[key] for key in ORIGIN},
    }  # fmt: skip


def jmh_rows() -> list:
    rows = []
    for path in sorted((RAW / "jmh").glob("*.json")):
        if path.name.endswith(".env.json"):
            continue
        env = json.loads(path.with_suffix(".env.json").read_text())
        if env["run_id"] != path.stem:
            raise SystemExit(f"{path.name}: env file has run_id {env['run_id']}")
        rows += rows_of_run(json.loads(path.read_text()), env, path.name)
    order = [list(PATHS).index, list(ENGINES).index]
    return sorted(
        rows, key=lambda r: (r["run_id"], order[0](r["path"]), order[1](r["engine"]), r["brands"])
    )


def rows_of_run(results: list, env: dict, name: str) -> list:
    """One row for each combination. The first run, of ContainmentBench, had exact matches only."""
    cases = {(c["path"], c["engine"], c["brands"]): c for c in env.get("cases", ())}
    rows = {}
    medians = {}
    for r in results:
        metric = r["primaryMetric"]
        if metric["scoreUnit"] != "ns/op":
            raise SystemExit(f"{name}: unit {metric['scoreUnit']}")
        brands = int(r["params"]["brands"])
        key = (r["params"].get("path", "exact"), r["params"]["engine"], brands)
        if r.get("mode") == "sample":
            medians[key] = f"{metric['scorePercentiles']['50.0']:.1f}"
            continue
        case = cases.get(key, {"actual_brands": brands, "unit": "names", "sample": 1000})
        low, high = metric["scoreConfidence"]
        rows[key] = jmh_row(*key, env) | {
            "actual_brands": case["actual_brands"],
            "per": {"names": "name", "entries": "entry"}[case["unit"]],
            "sample": case["sample"],
            "ns": f"{metric['score']:.1f}",
            "ci_low": f"{low:.1f}",
            "ci_high": f"{high:.1f}",
            "per_second": round(1e9 / metric["score"]),
            "bytes": f"{r['secondaryMetrics']['gc.alloc.rate.norm']['score']:.1f}",
        }
    for key, median in medians.items():
        rows[key]["median_ns"] = median
    for skip in env.get("skipped", ()):
        if skip["reason"].startswith("does not fit"):  # the others do not exist
            key = (skip["path"], skip["engine"], skip["brands"])
            rows[key] = jmh_row(*key, env) | {"note": "not measured: " + skip["reason"]}
    return list(rows.values())


def write_csv(rows: list, columns: list, path: Path) -> None:
    with path.open("w", encoding="utf-8", newline="") as f:
        out = csv.DictWriter(f, columns, lineterminator="\n")
        out.writeheader()
        out.writerows(rows)


def measured(rows: list, **wanted) -> list:
    """The rows with numbers and these values, of the newest run that has any."""
    found = [r for r in rows if r["ns"] and all(r[k] == v for k, v in wanted.items())]
    run_id = max((r["run_id"] for r in found), default=None)  # run ids start with the time
    return [r for r in found if r["run_id"] == run_id]


def write_chart(rows: list, lines: dict, column: str, ylabel: str, title: str, path: Path) -> None:
    """Time by number of brands, a line for each value of a column. The rows are of one run."""
    import matplotlib  # here, so that a check without results does not need it

    matplotlib.use("svg")
    import matplotlib.pyplot as plt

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
    for value, (label, color, marker, line) in lines.items():
        points = [r for r in rows if r[column] == value]
        if not points:
            continue
        x = [r["actual_brands"] for r in points]
        y = [float(r["ns"]) for r in points]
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
    ax.set_ylabel(f"{ylabel} (average, 99.9% CI)")
    ax.grid(True, which="major", color="#e4e4e4", linewidth=0.8)
    ax.set_axisbelow(True)
    ax.spines[["top", "right"]].set_visible(False)
    ax.spines[["left", "bottom"]].set_color("#c8c8c8")
    origin = rows[0]
    fig.suptitle(f"{title} ({origin['env']})", fontsize=13, y=0.98)
    run = f"run {origin['run_id']}, commit {origin['git_sha'][:12]}"
    fig.text(0.5, 0.915, run, fontsize=9, color="#666666", ha="center", va="top")
    # Above the lines, which may run anywhere.
    fig.legend(frameon=False, loc="upper center", bbox_to_anchor=(0.5, 0.885), ncols=len(lines), fontsize=9)
    fig.tight_layout(rect=(0, 0, 1, 0.84))
    fig.savefig(path, metadata={"Date": None, "Creator": None})
    plt.close(fig)


def origin(doc: dict) -> dict:
    return {key: doc[key] for key in ORIGIN}


def write_json(doc: dict, path: Path) -> None:
    path.write_text(json.dumps(doc, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")


def cell(text: str) -> int | float | str | None:
    for number in (int, float):
        try:
            return number(text)
        except ValueError:
            pass
    return text or None


def write_table_json(table: Path, path: Path, charts: list | None = None) -> None:
    """A table with whatever columns it has; the page shows them in this order."""
    with table.open(encoding="utf-8", newline="") as f:
        reader = csv.DictReader(f)
        rows = [{key: cell(value) for key, value in row.items()} for row in reader]
    newest = max(rows, key=lambda r: r["run_id"] or "")
    doc = origin(newest) | {"columns": reader.fieldnames, "rows": rows}
    write_json(doc if charts is None else doc | {"charts": charts}, path)


def write_jmh(out: Path) -> list:
    rows = jmh_rows()
    if not rows:
        raise SystemExit("no raw results in results/raw/jmh; run make bench first")
    (out / "charts").mkdir(exist_ok=True)
    write_csv(rows, COLUMNS, out / SUMMARY)
    scaling = measured(rows, path="exact")
    title = "Time to find the brands in one name"
    write_chart(
        scaling, ENGINES, "engine", "ns per name", f"{title}, exact matches", out / CHART
    )
    charts = [
        {"file": Path(CHART).name, "title": f"{title}, exact matches, by engine"} | origin(scaling[0])
    ]
    written = [SUMMARY, CHART, JMH_JSON]
    typo = measured(rows, path="typo", engine="custom")
    if typo:
        run = [r for r in rows if r["ns"] and r["run_id"] == typo[0]["run_id"] and r["engine"] == "custom"]
        title = "Time of the FirstCert index, by kind of match"
        write_chart(run, PATHS, "path", "ns per name or entry", title, out / PATHS_CHART)
        charts.append({"file": Path(PATHS_CHART).name, "title": title} | origin(run[0]))
        written.append(PATHS_CHART)
    write_table_json(out / SUMMARY, out / JMH_JSON, charts)
    return written


def raw_csv(pattern: str) -> list:
    """The rows of all raw CSV files with such a name, the oldest run first."""
    rows = []
    for path in sorted(RAW.glob(pattern)):
        with path.open(encoding="utf-8", newline="") as f:
            rows += csv.DictReader(f)
    return rows


def write_jol(out: Path) -> list:
    """The newest run."""
    rows = raw_csv("jol/*.csv")
    if not rows:
        return []
    rows = [r for r in rows if r["run_id"] == rows[-1]["run_id"]]
    write_csv(rows, list(rows[0]), out / JOL)
    write_table_json(out / JOL, out / JOL_JSON)
    return [JOL, JOL_JSON]


def write_jfr_fix(out: Path) -> list:
    rows = raw_csv("jfr/fix_*.csv")
    if not rows:
        return []
    write_csv(rows, list(rows[0]), out / JFR_FIX)
    return [JFR_FIX]


def number(value: float) -> str:
    """Three digits are enough to compare with a prediction."""
    return f"{value:,.0f}" if value >= 100 else f"{value:.3g}"


def predictions(jmh: list, jol: list, kills: list) -> list:
    """Every prediction of preregistration.md beside its result, met or not."""
    rows = []

    def add(what: str, predicted: str, value=None, unit="", met=None, source=None, note="") -> None:
        rows.append(
            {
                "prediction": what,
                "predicted": predicted,
                "measured": "" if value is None else f"{number(value)} {unit}".strip(),
                "result": "not measured yet" if value is None else "met" if met else "missed",
                "note": note,
                **{key: source[key] if source else "" for key in ORIGIN},
            }
        )

    def find(column: str, **wanted):
        return next((r for r in measured(jmh, **wanted) if r[column]), None)

    def memory(structure: str):
        return next(
            (r for r in jol if r["structure"] == structure and r["brands"] == "200000"
             and r["compact_headers"] == "false" and r["bytes"]), None,
        )  # fmt: skip

    def compare(what, predicted, row, value, unit, met, note="") -> None:
        if row is None:
            add(what, predicted, note=note)
        else:
            add(what, predicted, value(row), unit, met(value(row)), row, note)

    at_200k = {"brands": 200_000}
    rate = lambda r: int(r["per_second"])  # noqa: E731
    compare(
        "Index, exact and typo matches, 200,000 brands, one core", "at least 50,000 names/s",
        find("ns", path="typo", engine="custom", **at_200k), rate, "names/s", lambda v: v >= 50_000,
    )  # fmt: skip
    compare(
        "Index with approximate matches, 200,000 brands, median", "at most 40 µs per name",
        find("median_ns", path="approx", engine="custom", **at_200k),
        lambda r: float(r["median_ns"]) / 1000, "µs", lambda v: v <= 40,
    )  # fmt: skip
    compare(
        "Naive search, exact matches, 200,000 brands", "at most 200 names/s",
        find("ns", path="exact", engine="naive", **at_200k), rate, "names/s", lambda v: v <= 200,
    )  # fmt: skip
    mb = lambda r: int(r["bytes"]) / 1e6  # noqa: E731
    compare(
        "Memory of the index, 200,000 brands", "at most 200 MB",
        memory("brand_index"), mb, "MB", lambda v: v <= 200,
    )  # fmt: skip
    compare(
        "Memory of a HashMap<String,int[]> with the same keys", "at least 600 MB",
        memory("hashmap_int_array"), mb, "MB", lambda v: v >= 600,
    )  # fmt: skip
    recall = "Recall at least 6 hours before the listing, 500 alerts a day: "
    for detector, share in (
        ("FirstCert", "20 to 40%"), ("phishing_catcher", "5 to 15%"),
        ("phishing_catcher with the phished brands", "10 to 25%"), ("dnstwist", "at most 5%"),
        ("random order", "about 0"),
    ):  # fmt: skip
        add(recall + detector, share)
    add("Replay on one t4g.small, limited by the network", "about 10,000 entries/s")
    add("Replay with 4 workers instead of one", "at least 3.3 times as fast")
    early = sum("ended_early" in k for k in kills)
    kills = [k for k in kills if "ended_early" not in k]
    slowest = max(kills, key=lambda k: k["reclaim_s"], default=None)
    every = f"The worst of {len(kills)} kills on one machine." if kills else ""
    if early:
        every = f"{every} {early} more ended early, without numbers.".strip()
    compare(
        "Recovery after a node was killed", "at most 15 s",
        slowest, lambda k: k["reclaim_s"], "s", lambda v: v <= 15, every,
    )  # fmt: skip
    for what, column in (("lost", "missing_keys"), ("stored twice or added", "extra_keys")):
        worst = max(kills, key=lambda k: k[column], default=None)
        compare(
            f"Alerts {what} after a node was killed", "0",
            worst, lambda k, c=column: k[c], "", lambda v: v == 0, every,
        )  # fmt: skip
    for what in (
        "FirstCert under 1.5 times phishing_catcher with the phished brands",
        "more than 5,000 alerts a day with under 5% precision at K",
        "under 2 times as fast with 4 workers",
        "fewer than 100 evaluation domains",
    ):
        add("Embarrassing if it happens: " + what, "does not happen")
    return rows


def write_predictions(jmh: list, out: Path) -> list:
    kills = [json.loads(p.read_text()) for p in sorted((RAW / "failure").glob("node_kill_*.json"))]
    jol = raw_csv("jol/*.csv")
    newest = [r for r in jol if r["run_id"] == jol[-1]["run_id"]]
    rows = predictions(jmh, newest, kills)
    if all(r["run_id"] == "" for r in rows):
        return []
    write_csv(rows, list(rows[0]), out / PREDICTIONS)
    write_table_json(out / PREDICTIONS, out / PREDICTIONS_JSON)
    return [PREDICTIONS, PREDICTIONS_JSON]


def write_failure_json(paths: list, path: Path) -> None:
    """All failure tests as they were saved, the oldest first."""
    runs = sorted((json.loads(p.read_text()) for p in paths), key=lambda r: r["run_id"])
    write_json(origin(runs[-1]) | {"runs": runs}, path)


# One row for each test and run. recover_s: from the end of the disturbance to the first new tile, or
# after a worker was lost, until the last of its units had a new owner. Empty: not measured.
FAILURE_COLUMNS = [
    "test", "broken", "passed", "recover_s", "alerts_missing", "alerts_extra", "alerts_changed",
    "digest_match", "audit", "tiles", "tiles_proven", "entries_fetched_twice", "note", *ORIGIN,
]  # fmt: skip


def failure_row(r: dict) -> dict:
    kind = r["kind"]
    broken = {
        "node_kill": lambda: "one of 3 workers killed"
        + ("" if r.get("detectors", "firstcert") == "firstcert" else ", all detectors"),
        "node_freeze": lambda: f"one of 3 workers frozen for {r['freeze_s']} s",
        "database_pause": lambda: f"database stood still for {r['pause_s']} s",
        "log_outage": lambda: f"log not reachable for {r['outage_s']} s",
        "log_faults": lambda: f"log slow ({r['latency_ms'] / 1000:g} s an answer), {r['fail_rate']:.0%} of the"
        f" requests refused, all of them for {r['outage_s']} s",
        "malformed_tiles": lambda: f"{len(r['broken_tiles'])} broken tiles from the log",
    }[kind]
    note = {
        "node_freeze": lambda: f"{r['units_given_up_by_itself'] + r['units_given_up_after_heartbeat']} units given"
        f" up by the worker itself, {r['fenced_commits']} commits refused, {r['late_alerts']} late alerts",
        "database_pause": lambda: f"no progress for {r['stall_s']:g} s, largest heap {r['heap_peak_mib']} of"
        f" {r['heaps'][0]['heap_limit_mib']} MiB",
        "log_faults": lambda: f"{r['tiles_refused']} requests refused, job took {r['job_s']} s",
        "malformed_tiles": lambda: f"{r['rejected']} entries rejected, {r['rejected_expected']} expected;"
        f" {r['alerts_lost_with_rejected_entries']} alerts lost with them; the audit has to fail",
    }.get(kind, lambda: "")
    row = dict.fromkeys(FAILURE_COLUMNS, "") | {"test": kind, "passed": yes(r["passed"])} | origin(r)
    if "ended_early" in r:
        return row | {"broken": kind.replace("_", " "), "note": "ended early: " + r["ended_early"]}
    named = [f"tile {t}" for t in r.get("tiles_named_by_audit", ())]
    audit = {True: "passed", False: "failed", None: "not run"}[r.get("audit_passed")]
    return row | {
        "broken": broken(),
        "recover_s": r.get("reclaim_s", r.get("resumed_after_s", "")),
        "alerts_missing": r["missing_keys"],
        "alerts_extra": r["extra_keys"],
        "alerts_changed": r["changed_alerts"],
        "digest_match": yes(r["digest_match"]),
        "audit": audit + (": " + ", ".join(named) if named else ""),
        "tiles": r["tiles"],
        "tiles_proven": r.get("tiles_proven", ""),
        "entries_fetched_twice": r["refetched_entries"],
        "note": note(),
    }


def yes(value: bool) -> str:
    return "yes" if value else "no"


SCALEOUT_COLUMNS = [
    "label", "setup", "workers", "cpus_per_worker", "memory_mib_per_worker", "units_at_once", "downloads_at_once",
    "entries", "entries_per_s", "work_s", "wall_s", "memory_peak_mib", "collectors", "digest_match",
    "audit", "passed", "series", "position", "note", *ORIGIN,
]  # fmt: skip


def scaleout_row(r: dict) -> dict:
    """work_s and entries_per_s leave out the start of the processes; wall_s has it."""
    row = dict.fromkeys(SCALEOUT_COLUMNS, "")
    row |= {k: r[k] for k in SCALEOUT_COLUMNS if k in r} | {"passed": yes(r["passed"])}
    if "ended_early" in r:
        return row | {"note": "ended early: " + r["ended_early"]}
    return row | {
        "units_at_once": r["workers"] * r["units_at_once_per_worker"],
        "downloads_at_once": r["workers"] * r["downloads_at_once_per_worker"],
        "digest_match": yes(r["digest_match"]),
        "audit": "passed" if r["audit_passed"] else "failed",
    }


def raw_json(folder: str) -> list:
    """The raw JSON files of a folder, the oldest run first."""
    docs = [json.loads(p.read_text()) for p in (RAW / folder).glob("*.json")]
    return sorted(docs, key=lambda r: r["run_id"])


def regenerate(out: Path) -> list:
    """Writes every published file that there are raw results for, and returns their names."""
    written = []
    out.mkdir(parents=True, exist_ok=True)
    raw = RAW / "jmh"
    has_jmh = raw.is_dir() and any(raw.iterdir())
    if has_jmh:
        written += write_jmh(out)
    written += write_jol(out)
    written += write_jfr_fix(out)
    written += write_predictions(jmh_rows() if has_jmh else [], out)
    failures = sorted((RAW / "failure").glob("*.json"))
    if failures:
        write_failure_json(failures, out / FAILURE_JSON)
        written.append(FAILURE_JSON)
        write_csv([failure_row(r) for r in raw_json("failure")], FAILURE_COLUMNS, out / FAILURE)
        written.append(FAILURE)
    scaleout = raw_json("scaleout")
    if scaleout:
        write_csv([scaleout_row(r) for r in scaleout], SCALEOUT_COLUMNS, out / SCALEOUT)
        written.append(SCALEOUT)
    return written


def check_origin(doc: dict, name: Path) -> None:
    if doc.get("env") not in ("aws", "local"):
        raise SystemExit(f"{name}: env is {doc.get('env')}")
    if not re.fullmatch(r"[0-9a-f]{40}", str(doc.get("git_sha"))):
        raise SystemExit(f"{name}: git_sha is {doc.get('git_sha')}, not a clean commit")
    if not doc.get("run_id") or doc["run_id"] not in name.name:
        raise SystemExit(f"{name}: run_id is {doc.get('run_id')}")


def check_provenance() -> None:
    """Every file under results/raw says which run, environment and commit it is from."""
    for path in sorted(RAW.rglob("*.csv")):
        with path.open(encoding="utf-8", newline="") as f:
            for row in csv.DictReader(f):
                check_origin(row, path.relative_to(RAW))
    for path in sorted(RAW.rglob("*.txt")):
        with path.open(encoding="utf-8") as f:
            head = dict(re.findall(r"(run_id|env|git_sha): (\S+?)(?:,|\s)", f.readline()))
        check_origin(head, path.relative_to(RAW))
    for path in sorted(RAW.rglob("*.json")):
        # What JMH writes has a file of its own for these, which jmh_rows reads.
        if path.parent == RAW / "jmh" and not path.name.endswith(".env.json"):
            continue
        name = path.relative_to(RAW)
        doc = json.loads(path.read_text())
        if not isinstance(doc, dict):
            raise SystemExit(f"{name}: not a JSON object")
        check_origin(doc, name)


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
    published = [p for g in ("*.json", "*.csv", "charts/*") for p in results.glob(g)]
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
            raise SystemExit("no raw results yet; run make bench first")
