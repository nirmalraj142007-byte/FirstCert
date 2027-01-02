#!/usr/bin/env bash
# What does splitting the work cost, or gain, when the machine stays the same? The slice replayed by
# one worker with 8 CPUs and 4 GB and by four with 2 CPUs and 1 GB each, three times, in turns.
#   chaos/equal_resources_local.sh [--trial <tiles>]
# Units in work, parallel downloads and heap are equal in total, otherwise the limits would be
# compared. Needs a quiet machine with 6 GB of free memory, and a reference of the same range
# (chaos/reference_local.sh) in the same database. Every replay is audited and saved by itself:
# results/raw/scaleout/local_equal_<run_id>.json (a trial: build/chaos/). Exit code 1 if a check fails.
set -euo pipefail
cd "$(dirname "$0")/.."
. chaos/lib.sh
parse_args "$@"
KIND=equal_resources
RESULT_KIND=scaleout
RESULT_NAME=local_equal
SETUPS=(one8 four2 one8 four2 one8 four2)

# What bench.py looks at before it starts; the CPU of Windows too, which Linux does not show.
load() { python3 -c 'import json, sys; sys.path.insert(0, "scripts"); import bench; print(json.dumps(bench.snapshot()))'; }

if [ "$TRIAL_TILES" = 0 ]; then
  before=$(load)
  say "load before the start: $before"
  jq -e '.busy_cores <= 1 and (.windows_host_cpu_percent // 0) <= 15' <<<"$before" >/dev/null \
    || die "other programs use the CPU; close them first"
  [ "$(awk '$1 == "MemAvailable:" { print int($2 / 1024) }' /proc/meminfo)" -ge 5800 ] || die "less than 5.8 GB of memory is free"
fi

start_services
find_reference
series=$(date -u +%Y%m%dT%H%M%SZ)
failed=0
position=0
for setup in "${SETUPS[@]}"; do
  position=$((position + 1))
  saved=
  workers=
  export COMPOSE_FILE=docker-compose.yml:chaos/compose.$setup.yml
  count=1
  [ "$setup" = one8 ] || count=4
  before=null
  [ "$TRIAL_TILES" != 0 ] || before=$(load)
  create_job
  start_workers $count
  finish_job "$workers"
  peak=$(memory_peak)
  wall_s=$(sql -c "SELECT round(extract(epoch FROM finished_at - created_at), 2) FROM jobs WHERE job_id = $job")
  # From the first worker that was ready to the last one that ended, without the start of the
  # processes and the loading of the index: each worker logs how long it worked.
  runs=$(for id in $workers; do
    docker logs "$id" 2>&1 | jq -cR 'fromjson?' | jq -cs '
      def seconds: capture("^(?<s>[^.]+)\\.(?<f>[0-9]+)") | (.s + "Z" | fromdateiso8601) + ("0." + .f | tonumber);
      (map(select(.breaker_open_total != null))[0]) as $end
      | (map(select(.collectors != null))[0]) as $jvm
      | {ready: (($end."@timestamp" | seconds) - ($end.millis | tonumber) / 1000), ended: ($end."@timestamp" | seconds),
         entries: ($end.entries | tonumber), processors: ($jvm.processors | tonumber), collectors: $jvm.collectors,
         heap_peak_mib: (map(select(.message == "heap").heap_used_mib | tonumber) | max)}'
  done | jq -cs .)
  check_job
  totals=$(worker_totals "$workers")
  result=$(jq -n "${check_args[@]}" --arg setup "$setup" --arg series "$series" --argjson position $position \
    --argjson workers $count --argjson units "$(sql -c "SELECT count(*) FROM work_units WHERE job_id = $job")" \
    --argjson runs "$runs" --argjson wall "$wall_s" --argjson totals "$totals" --argjson load "$before" --argjson peak "$peak" \
    --argjson config "$(docker compose config --format json | jq -c '.services.worker
        | {cpus_per_worker: .cpus, memory_mib_per_worker: (.mem_limit | tonumber / 1048576),
           units_at_once_per_worker: (.environment.FC_MAX_UNITS | tonumber),
           downloads_at_once_per_worker: (.environment.FC_MAX_FETCH_PER_LOG | tonumber),
           java_opts: .environment.JAVA_OPTS}')" '
    (($runs | map(.ended) | max) - ($runs | map(.ready) | min)) as $work
    | {kind: "equal_resources", label: "local, equal total resources", setup: $setup, series: $series,
       position: $position, workers: $workers} + $config
    + {units: $units, entries: ($to - $from), wall_s: $wall, work_s: ($work * 100 | round / 100),
       entries_per_s: (($to - $from) / $work | round), entries_per_s_wall: (($to - $from) / $wall | round),
       collectors: ($runs[0].collectors), processors_seen: ($runs | map(.processors) | add),
       heap_peaks_mib: ($runs | map(.heap_peak_mib)), entries_by_worker: ($runs | map(.entries)),
       retries: $totals.retries, load_before: $load}
    + '"$CHECKED"' + {memory_peak_mib: $peak}
    | .passed = ('"$CHECKS"')')
  save_result
  jq -c '{position, setup, entries_per_s, work_s, wall_s, heap_peaks_mib, memory_peak_mib, digest_match, audit_passed, passed}' <<<"$result"
  [ "$(jq .passed <<<"$result")" = true ] || failed=$((failed + 1))
  mkdir -p "$OUT/$position-$setup"
  OUT=$OUT/$position-$setup remove_containers worker
done
workers=
[ $failed = 0 ] || die "$failed of ${#SETUPS[@]} replays failed a check"
