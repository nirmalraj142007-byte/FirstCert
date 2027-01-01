#!/usr/bin/env bash
# Three workers replay the slice; when half of the units are done, the server of the log is cut off
# the network for three minutes. No worker may end: they wait, give units back if need be, and then finish the job
# with exactly the alerts of the reference and an audit that proves every tile.
#   chaos/log_outage_local.sh [--trial <tiles>]
# Needs a reference of the same range (chaos/reference_local.sh) in the same database. Writes
# results/raw/failure/log_outage_local_<run_id>.json (a trial: 15 seconds, build/chaos/). Exit code 1 if a check fails.
set -euo pipefail
cd "$(dirname "$0")/.."
. chaos/lib.sh
parse_args "$@"
OUTAGE_S=180
OPENED=3 # every worker's breaker at least once
# So short that no request has timed out yet.
[ "$TRIAL_TILES" = 0 ] || { OUTAGE_S=15; OPENED=0; }

start_services
find_reference
create_job
start_workers 3
server=$(ids fixture-log)

while true; do
  IFS='|' read -r done_units units < <(sql -c "
    SELECT count(*) FILTER (WHERE state = 'done'), count(*) FROM work_units WHERE job_id = $job")
  [ "$done_units" -lt "$units" ] || die "the job ended before the outage"
  [ $((done_units * 2)) -lt "$units" ] || break
  sleep 0.5
done
# Cut off and not stopped, because it would lose its count of requests.
network=firstcert_default
docker network disconnect "$network" "$server"
stopped=$SECONDS
say "cut the log off with $done_units of $units units done"

progress() { sql -c "SELECT (sum(done_upto - start_idx) / 256)::bigint FROM work_units WHERE job_id = $job"; }
sleep 5 # tiles that were fetched before are committed by now
progress_start=$(progress)
while [ $((SECONDS - stopped)) -lt $OUTAGE_S ]; do
  # shellcheck disable=SC2086
  [ "$(docker inspect -f '{{.State.Running}}' $workers | grep -c true)" = 3 ] || die "a worker has ended during the outage"
  sleep 5
done
progress_end=$(progress)
docker network connect --alias fixture-log "$network" "$server"
outage_s=$((SECONDS - stopped))
back=$SECONDS
say "the log is back after $outage_s s; $progress_end of $tiles tiles are done"
until [ "$(progress)" -gt "$progress_end" ]; do
  [ $((SECONDS - back)) -lt 300 ] || die "no progress 5 minutes after the outage"
  sleep 0.5
done
resumed_s=$((SECONDS - back))
say "the first new tiles are stored $resumed_s s after the log came back"
finish_job "$workers"
# Only now: after a unit is given back, a worker first takes one that nobody has had yet.
given_back=$(sql -c "SELECT count(*) FROM work_units WHERE job_id = $job AND lease_epoch > 1")
peak=$(memory_peak)
check_job

# What the workers counted themselves.
# shellcheck disable=SC2086
totals=$(for id in $workers; do docker logs "$id" 2>&1; done \
  | jq -cR 'fromjson? | select(.breaker_open_total != null)
      | {retries: (.retries | tonumber), opened: (.breaker_open_total | tonumber)}' \
  | jq -cs '{workers: length, retries: (map(.retries) | add), opened: (map(.opened) | add)}')
say "$given_back units were given back; retries and breakers: $totals"

result=$(jq -n "${check_args[@]}" --argjson units "$units" --argjson done_units "$done_units" \
  --argjson outage "$outage_s" --argjson resumed "$resumed_s" --argjson given_back "$given_back" \
  --argjson stored "$((progress_end - progress_start))" --argjson totals "$totals" --argjson expected $OPENED --argjson peak "$peak" '
  {kind: "log_outage", workers: 3, units: $units, units_done_at_outage: $done_units,
   outage_s: $outage, resumed_after_s: $resumed, units_given_back: $given_back,
   tiles_stored_in_outage: $stored, retries: $totals.retries, breaker_open_total: $totals.opened}
  + '"$CHECKED"' + {memory_peak_mib: $peak}
  | .passed = ('"$CHECKS"' and .tiles_stored_in_outage == 0 and $totals.workers == 3
      and .breaker_open_total >= $expected)')

save_failure log_outage_local
jq '{outage_s, resumed_after_s, units_given_back, retries, breaker_open_total, refetched_entries,
  missing_keys, extra_keys, changed_alerts, digest_match, open_units, bad_audits, audit_passed,
  tiles_proven, memory_peak_mib, passed}' <<<"$result"
[ "$(jq .passed <<<"$result")" = true ] || die "a check failed"
