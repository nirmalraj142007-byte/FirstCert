#!/usr/bin/env bash
# Three workers replay the slice from a log that is slow and unreliable: every answer takes two
# seconds, every fifth request is refused, and thirty seconds after the first tile it refuses
# everything for a minute. No worker may end, and the alerts must be exactly those of the reference.
#   chaos/logfaults_local.sh [--trial <tiles> | --tiles <n>]
# With two seconds an answer the whole slice takes long, hence --tiles: a shorter range with a
# reference of its own (chaos/reference_local.sh --tiles <n>), in the same database. Writes
# results/raw/failure/log_faults_local_<run_id>.json (a trial: build/chaos/). Exit code 1 if a check fails.
set -euo pipefail
cd "$(dirname "$0")/.."
. chaos/lib.sh
parse_args "$@"
KIND=log_faults
FAIL_RATE=0.2
LATENCY_MS=2000
OUTAGE_AFTER_S=30
OUTAGE_S=60
SEED=20270102
FINISH_S=3600
export FC_FIXTURE_ARGS="--fail-rate $FAIL_RATE --latency-ms $LATENCY_MS --outage-after $OUTAGE_AFTER_S --outage-for $OUTAGE_S --seed $SEED"

start_services
find_reference
create_job
start_workers 3
watch_progress
finish_job "$workers"
job_s=$(sql -c "SELECT round(extract(epoch FROM finished_at - created_at)) FROM jobs WHERE job_id = $job")
units=$(sql -c "SELECT count(*) FROM work_units WHERE job_id = $job")
given_back=$(sql -c "SELECT count(*) FROM work_units WHERE job_id = $job AND lease_epoch > 1")
refused=$(stat data_tiles_refused)
outage_begin=$(stat outage_begin_ms)
outage_end=$(stat outage_end_ms)
seconds() { awk -v ms="$1" 'BEGIN { printf "%.3f", ms / 1000 }'; }
peak=$(memory_peak)
check_job
totals=$(worker_totals "$workers")
read -r stall_s resumed_s < <(stall "$(seconds "$outage_begin")" "$(seconds "$outage_end")") \
  || die "no progress after the outage, see $OUT/progress.txt"
say "finished after $job_s s; $refused requests refused; first new tiles $resumed_s s after the outage; $given_back units taken over; $totals"

result=$(jq -n "${check_args[@]}" --argjson units "$units" --argjson seconds "$job_s" \
  --argjson fail_rate $FAIL_RATE --argjson latency $LATENCY_MS --argjson after $OUTAGE_AFTER_S \
  --argjson outage $OUTAGE_S --argjson seed $SEED --argjson refused "$refused" \
  --argjson stall "$stall_s" --argjson resumed "$resumed_s" --argjson given_back "$given_back" \
  --argjson totals "$totals" --argjson peak "$peak" '
  {kind: "log_faults", workers: 3, units: $units, fail_rate: $fail_rate, latency_ms: $latency,
   outage_after_s: $after, outage_s: $outage, seed: $seed, job_s: $seconds, tiles_refused: $refused,
   stall_s: $stall, resumed_after_s: $resumed, units_taken_over: $given_back,
   retries: $totals.retries, breaker_open_total: $totals.opened}
  + '"$CHECKED"' + {memory_peak_mib: $peak}
  | .passed = ('"$CHECKS"' and $totals.workers == 3 and .tiles_refused > 0 and .retries > 0
      and .breaker_open_total >= 3)')

save_result
jq '{job_s, tiles, tiles_refused, retries, breaker_open_total, stall_s, resumed_after_s, units_taken_over,
  refetched_entries, missing_keys, extra_keys, changed_alerts, digest_match, open_units, bad_audits,
  audit_passed, tiles_proven, memory_peak_mib, passed}' <<<"$result"
[ "$(jq .passed <<<"$result")" = true ] || die "a check failed"
