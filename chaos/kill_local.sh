#!/usr/bin/env bash
# Three workers replay the slice; when half of the units are done, the second one is killed with
# SIGKILL. The others must finish the job with exactly the alerts of the reference, and the audit must
# prove every tile with the log's signed checkpoint.
#   chaos/kill_local.sh [--trial <tiles>]
# Needs a reference of the same range (chaos/reference_local.sh) in the same database. Writes
# results/raw/failure/node_kill_local_<run_id>.json (a trial: build/chaos/). Exit code 1 if a check fails.
set -euo pipefail
cd "$(dirname "$0")/.."
. chaos/lib.sh
parse_args "$@"
PREDICTED_S=15

start_services

find_reference
create_job
start_workers 3
victim=$(docker compose ps -q --index 2 worker 2>/dev/null || true)
victim=${victim:-$(docker ps -q --no-trunc -f name='^firstcert-worker-2$')}
[ -n "$victim" ] || die "there is no container worker-2"
owner=${victim:0:12} # the host name of the container, which is the worker's id
survivors=$(grep -v "^$victim" <<<"$workers")

# Under load: at least half of the units are done and worker-2 has unfinished ones.
while true; do
  IFS='|' read -r done_units units held_before others killed_at < <(sql -c "
    SELECT count(*) FILTER (WHERE state = 'done'), count(*),
      coalesce(string_agg(unit_id::text, ',' ORDER BY unit_id)
        FILTER (WHERE state = 'leased' AND owner = '$owner'), ''),
      count(*) FILTER (WHERE state = 'leased' AND owner <> '$owner'), clock_timestamp()
    FROM work_units WHERE job_id = $job")
  [ "$done_units" -lt "$units" ] || die "the job ended before the kill"
  if [ $((done_units * 2)) -ge "$units" ] && [ -n "$held_before" ]; then
    break
  fi
  [ "$(docker inspect -f '{{.State.Running}}' "$victim")" = true ] || die "worker-2 has ended by itself"
  sleep 0.5
done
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

save_failure node_kill_local
jq '{units_held: (.units_held | length), reclaim_s, reclaim_median_s, prediction_met, refetched_entries,
  missing_keys, extra_keys, changed_alerts, digest_match, open_units, bad_audits, audit_passed,
  tiles_proven, memory_peak_mib, passed}' <<<"$result"
[ "$(jq .passed <<<"$result")" = true ] || die "a check failed"
