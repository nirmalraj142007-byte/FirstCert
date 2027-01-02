#!/usr/bin/env bash
# One worker over the slice; the digest of its alerts is the reference for chaos/kill_local.sh.
#   chaos/reference_local.sh [--trial <tiles>] [--detectors all]
# Writes results/raw/reference/<run_id>.json (a trial: build/chaos/reference/).
set -euo pipefail
cd "$(dirname "$0")/.."
. chaos/lib.sh
parse_args "$@"

start_services
create_job
start_workers 1
finish_job "$workers"
[ "$requests" = "$tiles" ] || die "one worker should fetch every tile once"
[ "$not_found" = 0 ] || die "$not_found requests were answered with 404"
fc digest --job "$job" --save --out "$REFERENCES"
say "seconds from the creation of the job to its end: $(sql -c "
  SELECT round(extract(epoch FROM finished_at - created_at)) FROM jobs WHERE job_id = $job")"
say "most memory of all containers together: $(memory_peak) MiB"
