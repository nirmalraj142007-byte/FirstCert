#!/usr/bin/env bash
# Three workers replay the slice; when half of the units are done, the second one is killed with
# SIGKILL. The others must finish the job with exactly the alerts of the reference, and the audit must
# prove every tile with the log's signed checkpoint.
#   chaos/kill_local.sh [--trial <tiles>] [--detectors all]
# Needs a reference of the same range (chaos/reference_local.sh) in the same database. Writes
# results/raw/failure/node_kill_local_<run_id>.json (a trial: build/chaos/). Exit code 1 if a check fails.
set -euo pipefail
cd "$(dirname "$0")/.."
. chaos/lib.sh
parse_args "$@"
PREDICTED_S=15
KIND=node_kill
[ "$DETECTORS" = firstcert ] || RESULT_NAME=node_kill_${DETECTORS}_local

start_services

find_reference
create_job
start_workers 3
second_worker
survivors=$(grep -v "^$victim" <<<"$workers")

# Under load: at least half of the units are done and worker-2 has unfinished ones.
wait_for_progress 50 "$owner"
killed_at=$clock
docker kill --signal=KILL "$victim" >/dev/null
say "killed worker-2 ($owner) with $done_units of $units units done; it held units $held_before, the others $others"

reclaim=$(sql -v job="$job" -v owner="$owner" -v killed_at="$killed_at" -f - <chaos/reclaim.sql)
say "reclaimed: $reclaim"
finish_job "$survivors"
peak=$(memory_peak)

check_job

result=$(jq -n "${check_args[@]}" \
  --argjson reclaim "$reclaim" --argjson units "$units" --argjson done_units "$done_units" \
  --arg held "$held_before" --argjson others "$others" --argjson predicted $PREDICTED_S \
  --argjson peak "$peak" '
  {kind: "node_kill", workers: 3, units: $units, units_done_at_kill: $done_units,
   units_of_others_at_kill: $others,
   units_held_before_kill: ($held | split(",") | map(tonumber))}
  + $reclaim
  + {predicted_reclaim_s: $predicted,
     prediction_met: ($reclaim.reclaim_s != null and $reclaim.not_reclaimed == 0 and $reclaim.reclaim_s <= $predicted)}
  + '"$CHECKED"' + {memory_peak_mib: $peak}
  # The prediction is shown but decides nothing: these are the checks.
  | .passed = ('"$CHECKS"' and (.units_held | length) > 0 and .not_reclaimed == 0)')

save_result
jq '{units_held: (.units_held | length), reclaim_s, reclaim_median_s, prediction_met, refetched_entries,
  missing_keys, extra_keys, changed_alerts, digest_match, open_units, bad_audits, audit_passed,
  tiles_proven, memory_peak_mib, passed}' <<<"$result"
[ "$(jq .passed <<<"$result")" = true ] || die "a check failed"
