#!/usr/bin/env python3
"""Runs ContainmentBench and saves the raw output as results/raw/jmh/<run_id>.json, with the
machine, load and commit in <run_id>.env.json. Takes 10 to 15 minutes. Stdlib only.

    python3 scripts/bench_quick.py [--allow-load]

Refuses to start from uncommitted changes, or while other programs use the CPU. Does not save a
run during which the machine was busier than the benchmark alone makes it. --allow-load turns
the two CPU checks into a note in the env file.
"""

import argparse
import json
import os
import platform
import secrets
import shutil
import statistics
import subprocess
import sys
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUTPUT = ROOT / "bench/build/results/jmh/results.json"
RAW = ROOT / "results/raw/jmh"
GRADLE = ["./gradlew", "--max-workers=2"]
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


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--allow-load", action="store_true")
    allow_load = parser.parse_args().allow_load

    # Earlier results may still be uncommitted; they do not change what is measured.
    if git("status", "--porcelain", "--", ".", ":!results"):
        sys.exit("There are uncommitted changes. Commit first, so that git_sha is what is measured.")
    git_sha = git("rev-parse", "HEAD")
    subprocess.run([*GRADLE, ":bench:jmhJar"], cwd=ROOT, check=True)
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
    run_id = time.strftime("%Y%m%dT%H%M%SZ", started) + "-" + secrets.token_hex(3)
    during = []
    done = threading.Event()

    def watch() -> None:
        while not done.is_set():
            during.append(busy_cores(5))

    watcher = threading.Thread(target=watch, daemon=True)
    watcher.start()
    try:
        # --rerun: never an earlier, up-to-date output.
        subprocess.run([*GRADLE, ":bench:jmh", "--rerun"], cwd=ROOT, check=True)
    finally:
        done.set()
        watcher.join()
    finished = time.gmtime()
    after = snapshot()
    print("after:", json.dumps(after), flush=True)

    if git("rev-parse", "HEAD") != git_sha or git("status", "--porcelain", "--", ".", ":!results"):
        sys.exit("The checkout changed during the run; nothing saved.")
    median = statistics.median(during)
    if median > MAX_RUN_CORES:
        problems.append(f"{median} cores were busy during the run (median)")
        if not allow_load:
            sys.exit(f"Nothing saved ({OUTPUT.relative_to(ROOT)} stays): {problems[-1]}")

    results = json.loads(OUTPUT.read_text())
    RAW.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(OUTPUT, RAW / f"{run_id}.json")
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
    }
    (RAW / f"{run_id}.env.json").write_text(json.dumps(env, indent=2) + "\n")
    print(f"wrote results/raw/jmh/{run_id}.json and .env.json; next: make results")


if __name__ == "__main__":
    main()
