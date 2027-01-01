#!/usr/bin/env python3
"""Memory of the brand index and of two hash maps with the same delete-keys (bench, JolReport), with
and without compact object headers, as results/raw/jol/<run_id>.csv. Takes about 5 minutes and up to
5 GB. Stdlib only.

    python3 scripts/jol_report.py
"""

import subprocess
import time

from bench import JAR, ROOT, build_jar, clean_commit, new_run_id

COLUMNS = "structure,brands,actual_brands,bytes,bytes_per_brand,objects,compact_headers,note"
OPEN = [f"--add-opens=java.base/{p}=ALL-UNNAMED"
        for p in ("java.lang", "java.util", "java.util.concurrent.atomic")]


def main() -> None:
    git_sha = clean_commit()
    build_jar()
    run_id = new_run_id(time.gmtime())
    origin = f"{run_id},local,{git_sha}"
    lines = [f"{COLUMNS},run_id,env,git_sha"]
    for headers in ("-XX:-UseCompactObjectHeaders", "-XX:+UseCompactObjectHeaders"):
        command = ["java", "-Xmx5g", headers, "-Djdk.attach.allowAttachSelf=true",
                   "-XX:+EnableDynamicAgentLoading", *OPEN, "-cp", str(JAR),
                   "firstcert.bench.JolReport", str(ROOT)]  # fmt: skip
        with subprocess.Popen(command, stdout=subprocess.PIPE, text=True) as process:
            for line in process.stdout:
                if line.startswith("#"):
                    continue  # a remark of JOL
                print(line, end="", flush=True)
                lines.append(f"{line.rstrip()},{origin}")
        if process.returncode:
            raise SystemExit(f"JolReport ended with {process.returncode}")
    out = ROOT / "results/raw/jol" / f"{run_id}.csv"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("\n".join(lines) + "\n")
    print(f"wrote {out.relative_to(ROOT)}; next: make results")


if __name__ == "__main__":
    main()
