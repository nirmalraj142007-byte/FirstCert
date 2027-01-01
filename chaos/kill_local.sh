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

# The newest reference of this range.
reference=
for file in $(ls -r "$REFERENCES"/*.json 2>/dev/null); do
  if jq -e --arg log $LOG --argjson from $((from_tile * 256)) --argjson to $((to_tile * 256)) \
    '.range == [{log: $log, from: $from, to: $to}]' "$file" >/dev/null; then
    reference=$file
    break
  fi
done
[ -n "$reference" ] || die "there is no reference of this range; run chaos/reference_local.sh first"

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

report=$(fc digest --job "$job" --reference "$reference") || die "the digest failed, see $OUT/firstcert.log"
echo "$report" >"$OUT/digest.txt"
value() { field "$1" <<<"$report"; }

# A failed audit is saved like a passed one, and then this test fails below.
AUDITS=results/raw/audit
[ "$TRIAL_TILES" = 0 ] || AUDITS=$OUT
fc audit --job "$job" --source fixtures --fixtures-dir "$(dirname "$SLICE")" --save --out "$AUDITS" \
  >"$OUT/audit.txt" || true
audited() { field "$1" <"$OUT/audit.txt"; }
audit_file=$(audited saved)
[ -f "$audit_file" ] || die "the audit has no result, see $OUT/firstcert.log"
cat "$OUT/audit.txt" >&2

result=$(jq -n \
  --argjson reclaim "$reclaim" \
  --arg log $LOG --argjson from $((from_tile * 256)) --argjson to $((to_tile * 256)) \
  --arg reference "$(basename "$reference" .json)" \
  --argjson job "$job" --argjson units "$units" --argjson done_units "$done_units" \
  --arg held "$held_before" --argjson others "$others" --argjson predicted $PREDICTED_S \
  --argjson requests "$requests" --argjson not_found "$not_found" --argjson tiles "$tiles" \
  --argjson peak "$peak" \
  --argjson alerts "$(value alerts)" --arg digest "$(value digest)" \
  --argjson match "$(value digest_match)" --argjson missing "$(value missing_keys)" \
  --argjson extra "$(value extra_keys)" --argjson changed "$(value changed_alerts)" \
  --argjson open "$(value open_units)" --argjson bad "$(value bad_audits)" \
  --argjson processed "$(value processed)" --argjson rejected "$(value rejected)" \
  --argjson audit_ok "$(value audit_ok)" \
  --arg audit "$(basename "$audit_file" .json)" --argjson audit_passed "$(jq .passed "$audit_file")" \
  --argjson proven "$(audited tiles_proven)" --argjson root_ok "$(audited root_ok_units)" '
  {kind: "node_kill", workers: 3, job_id: $job, range: [{log: $log, from: $from, to: $to}],
   reference_run_id: $reference, units: $units, units_done_at_kill: $done_units,
   units_of_others_at_kill: $others,
   units_held_before_kill: ($held | split(",") | map(tonumber))}
  + $reclaim
  + {predicted_reclaim_s: $predicted,
     prediction_met: ($reclaim.reclaim_s != null and $reclaim.not_reclaimed == 0 and $reclaim.reclaim_s <= $predicted),
     tile_requests: $requests, tiles: $tiles, requests_not_found: $not_found,
     refetched_entries: (($requests - $tiles) * 256),
     alerts: $alerts, digest: $digest, digest_match: $match, missing_keys: $missing,
     extra_keys: $extra, changed_alerts: $changed,
     open_units: $open, bad_audits: $bad, processed: $processed, rejected: $rejected,
     audit_run_id: $audit, audit_passed: $audit_passed, tiles_proven: $proven, root_ok_units: $root_ok,
     memory_peak_mib: $peak}
  # The prediction is shown but decides nothing: these are the checks.
  | .passed = (.digest_match and .missing_keys == 0 and .extra_keys == 0 and .changed_alerts == 0
      and $audit_ok and $audit_passed and $proven == $tiles and $root_ok == $units
      and (.units_held | length) > 0 and .not_reclaimed == 0
      and .requests_not_found == 0 and .refetched_entries >= 0)')

if [ "$TRIAL_TILES" = 0 ]; then
  fc save-result --kind failure --name node_kill_local <<<"$result"
else
  echo "$result" >"$OUT/node_kill_local.json"
fi
jq '{units_held: (.units_held | length), reclaim_s, reclaim_median_s, prediction_met, refetched_entries,
  missing_keys, extra_keys, changed_alerts, digest_match, open_units, bad_audits, audit_passed,
  tiles_proven, memory_peak_mib, passed}' <<<"$result"
[ "$(jq .passed <<<"$result")" = true ] || die "a check failed"
