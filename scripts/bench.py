#!/usr/bin/env python3
"""Runs MatchBench and saves the raw output as results/raw/jmh/<run_id>.json, with the machine, load
and commit in <run_id>.env.json. Takes about an hour, with --quick 10 to 15 minutes. Stdlib only.

    python3 scripts/bench.py [--quick] [--allow-load]

--quick: exact matches only, with 1,000, 10,000 and 200,000 brands.

Refuses to start from uncommitted changes, or while other programs use the CPU. Does not save a
run during which the machine was busier than the benchmark alone makes it. --allow-load turns
the two CPU checks into a note in the env file.

The env file also has what MatchBench says about each combination: the real number of brands, the
size of the sample, and why it was skipped.
"""

import argparse
import json
import os
import platform
import re
import secrets
import shutil
import statistics
import subprocess
import sys
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUTPUT = ROOT / "bench/build/results/jmh"
RAW = ROOT / "results/raw/jmh"
JAR = ROOT / "bench/build/libs/bench-0.1.0-jmh.jar"
# The same for every engine; the most that leaves room for the rest in 7.6 GB.
HEAP = ["-Xms4g", "-Xmx4g"]
ALL_SIZES = "1000,10000,100000,200000,1000000"
# Benchmark and its parameters. Skipping a combination costs a start of the JVM, so most of those
# that do not exist are left out here.
FULL = [
    ("perName", {"path": "exact,typo,approx", "engine": "custom,ahocorasick,naive", "brands": ALL_SIZES}),
    ("perEntry", {"path": "full", "engine": "custom", "brands": ALL_SIZES}),
    ("oneName", {"path": "approx", "engine": "custom", "brands": "200000"}),
]
QUICK = [
    ("perName", {"path": "exact", "engine": "custom,ahocorasick,naive", "brands": "1000,10000,200000"}),
]
MAX_IDLE_CORES = 0.5  # used by everything else, before the start
MAX_RUN_CORES = 2.0  # median during the run: one benchmark thread, the compiler and the GC
MAX_HOST_PERCENT = 10.0  # Windows as a whole, before the start (WSL only)


def cpu_ticks():
    """Busy and total clock ticks of all cores since boot."""
    with open("/proc/stat") as f:
        t = [int(x) for x in f.readline().split()[1:9]]
    return sum(t) - t[3] - t[4], sum(t)


def busy_cores(seconds: float) -> float:
    busy, total = cpu_ticks()
    time.sleep(seconds)
    busy2, total2 = cpu_ticks()
    return round((busy2 - busy) / max(1, total2 - total) * os.cpu_count(), 2)


def host_cpu_percent():
    """CPU use of the Windows host, which /proc does not show; None outside WSL."""
    if not shutil.which("powershell.exe"):
        return None
    command = (
        r"(Get-Counter '\Processor(_Total)\% Processor Time' -SampleInterval 2 -MaxSamples 4)"
        ".CounterSamples | % { [int]($_.CookedValue * 10) }"
    )
    try:
        p = subprocess.run(
            ["powershell.exe", "-NoProfile", "-Command", command],
            capture_output=True, text=True, timeout=60,
        )
        return statistics.median(int(x) for x in p.stdout.split()) / 10
    except (OSError, ValueError, subprocess.SubprocessError):
        return None


def snapshot() -> dict:
    return {
        "loadavg": list(os.getloadavg()),
        "busy_cores": busy_cores(5),
        "windows_host_cpu_percent": host_cpu_percent(),
    }


def git(*args) -> str:
    return subprocess.run(
        ["git", *args], cwd=ROOT, check=True, capture_output=True, text=True
    ).stdout.strip()


def cpu_model() -> str:
    for line in Path("/proc/cpuinfo").read_text().splitlines():
        if line.startswith("model name"):
            return line.split(":", 1)[1].strip()
    return platform.machine()


def clean_commit() -> str:
    # Earlier results may still be uncommitted; they do not change what is measured.
    if git("status", "--porcelain", "--", ".", ":!results"):
        sys.exit("There are uncommitted changes. Commit first, so that git_sha is what is measured.")
    return git("rev-parse", "HEAD")


def new_run_id(started) -> str:
    return time.strftime("%Y%m%dT%H%M%SZ", started) + "-" + secrets.token_hex(3)


def build_jar() -> None:
    # Without a daemon, which would keep memory that the benchmark needs.
    subprocess.run(["./gradlew", "-q", "--no-daemon", ":bench:jmhJar"], cwd=ROOT, check=True)


def key(path, engine, brands) -> str:
    return f"{path} {engine} {brands}"


def combinations(parameters) -> list:
    return [
        key(path, engine, brands)
        for brands in parameters["brands"].split(",")
        for path in parameters["path"].split(",")
        for engine in parameters["engine"].split(",")
    ]


def told(log: str, what: str) -> dict:
    """What the setup printed about each combination, in the last fork that did."""
    found = [json.loads(m) for m in re.findall(rf"# {what} (\{{.*\}})", log)]
    return {key(d["path"], d["engine"], d["brands"]): d for d in found}


def run_part(benchmark, parameters, options) -> tuple:
    """Results, cases and skipped combinations; ends if one is neither measured nor skipped."""
    output = OUTPUT / f"{benchmark}.json"
    output.unlink(missing_ok=True)
    command = [
        "java", "-jar", str(JAR), f"MatchBench.{benchmark}$", "-foe", "false", "-prof", "gc",
        "-jvmArgs", " ".join(HEAP), "-rf", "json", "-rff", str(output), *options,
    ]  # fmt: skip
    for name, values in parameters.items():
        command += ["-p", f"{name}={values}"]
    lines = []
    with (OUTPUT / f"{benchmark}.log").open("w") as log, subprocess.Popen(
        command, cwd=ROOT / "bench", stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True
    ) as process:
        for line in process.stdout:
            lines.append(line)
            log.write(line)
            if line.startswith(("# Run progress", "# Parameters")) or "# skipped" in line:
                print(line.rstrip(), flush=True)
    if process.returncode:
        sys.exit(f"JMH ended with {process.returncode}, see {log.name}")
    text = "".join(lines)
    skipped = told(text, "skipped")
    results = {key(**r["params"]): r for r in json.loads(output.read_text())}
    for combination in combinations(parameters):
        if combination in skipped:
            results.pop(combination, None)  # did not fit in one of the forks
        elif len(results.get(combination, {}).get("primaryMetric", {}).get("rawData", ())) == 0:
            if "rawDataHistogram" not in results.get(combination, {}).get("primaryMetric", {}):
                sys.exit(f"{combination} failed, see {log.name}")
    return list(results.values()), list(told(text, "case").values()), list(skipped.values())


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--quick", action="store_true")
    parser.add_argument("--allow-load", action="store_true")
    parser.add_argument(
        "--trial", action="store_true", help="one short fork each, saves nothing under results/"
    )
    args = parser.parse_args()
    allow_load = args.allow_load or args.trial
    parts = QUICK if args.quick else FULL
    options = ["-f", "1", "-wi", "1", "-i", "1", "-w", "100ms", "-r", "100ms"] if args.trial else []

    git_sha = git("rev-parse", "HEAD") if args.trial else clean_commit()
    build_jar()
    OUTPUT.mkdir(parents=True, exist_ok=True)
    time.sleep(5)

    before = snapshot()
    print("before:", json.dumps(before), flush=True)
    problems = []
    if before["busy_cores"] > MAX_IDLE_CORES:
        problems.append(f"other programs used {before['busy_cores']} cores before the start")
    if (before["windows_host_cpu_percent"] or 0) > MAX_HOST_PERCENT:
        problems.append(f"the Windows host was at {before['windows_host_cpu_percent']}% CPU")
    if problems and not allow_load:
        subprocess.run("ps -eo pid,pcpu,comm --sort=-pcpu | head -6", shell=True)
        sys.exit("Not started: " + "; ".join(problems))

    started = time.gmtime()
    run_id = new_run_id(started)
    during = []
    done = threading.Event()

    def watch() -> None:
        while not done.is_set():
            during.append(busy_cores(5))

    watcher = threading.Thread(target=watch, daemon=True)
    watcher.start()
    results, cases, skipped = [], [], []
    try:
        for benchmark, parameters in parts:
            more = run_part(benchmark, parameters, options)
            for all_parts, part in zip((results, cases, skipped), more):
                all_parts.extend(part)
    finally:
        done.set()
        watcher.join()
    finished = time.gmtime()
    after = snapshot()
    print("after:", json.dumps(after), flush=True)

    if args.trial:
        print(f"trial: {len(results)} measured, {len(skipped)} skipped, nothing saved")
        return
    if git("rev-parse", "HEAD") != git_sha or git("status", "--porcelain", "--", ".", ":!results"):
        sys.exit("The checkout changed during the run; nothing saved.")
    median = statistics.median(during)
    if median > MAX_RUN_CORES:
        problems.append(f"{median} cores were busy during the run (median)")
        if not allow_load:
            sys.exit(f"Nothing saved ({OUTPUT.relative_to(ROOT)} stays): {problems[-1]}")

    RAW.mkdir(parents=True, exist_ok=True)
    (RAW / f"{run_id}.json").write_text(json.dumps(results, indent=1) + "\n")
    iso = "%Y-%m-%dT%H:%M:%SZ"
    env = {
        "kind": "jmh",
        "run_id": run_id,
        "env": "local",
        "git_sha": git_sha,
        "started": time.strftime(iso, started),
        "finished": time.strftime(iso, finished),
        "cpu_model": cpu_model(),
        "cores": os.cpu_count(),
        "kernel": platform.release(),
        "jdk_version": results[0]["jdkVersion"],
        "vm_version": results[0]["vmVersion"],
        "jvm_flags": results[0]["jvmArgs"],
        "load_before": before,
        "load_after": after,
        "busy_cores_during": {"median": median, "max": max(during), "samples": len(during)},
        "load_problems": problems,
        "cases": cases,
        "skipped": skipped,
    }
    (RAW / f"{run_id}.env.json").write_text(json.dumps(env, indent=2) + "\n")
    print(f"wrote results/raw/jmh/{run_id}.json and .env.json; next: make results")


if __name__ == "__main__":
    main()
