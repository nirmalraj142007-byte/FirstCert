#!/usr/bin/env bash
# Three workers replay the slice; when 30% of the units are done, the container of PostgreSQL stands
# still for thirty seconds: connections stay open, but nobody answers. No worker may end, their memory
# must stay bounded, and then they finish the job with exactly the alerts of the reference.
#   chaos/dbpause_local.sh [--trial <tiles>]
# The workers log their heap every second, because the image has no JDK tools. Needs a reference of
# the same range (chaos/reference_local.sh) in the same database. Writes
# results/raw/failure/database_pause_local_<run_id>.json (a trial: build/chaos/). Exit code 1 if a check fails.
set -euo pipefail
cd "$(dirname "$0")/.."
. chaos/lib.sh
parse_args "$@"
KIND=database_pause
PAUSE_S=30
export FC_HEAP_LOG_SECONDS=1

start_services
find_reference
create_job
start_workers 3
watch_progress
wait_for_progress 30
database=$(ids postgres)
docker pause "$database" >/dev/null
paused_at=$(now)
start=$SECONDS
say "the database stands still, with $done_units of $units units done"
ended=0
while [ $((SECONDS - start)) -lt $PAUSE_S ]; do
  [ "$(running)" = 3 ] || ended=$((3 - $(running)))
  sleep 1
done
back_at=$(now) # before the command: the first commits are stored while it still runs
docker unpause "$database" >/dev/null
pause_s=$((SECONDS - start))
say "the database is back after $pause_s s; $ended workers have ended in the meantime"
[ "$ended" = 0 ] || die "$ended workers have ended while the database stood still"
finish_job "$workers"
given_back=$(sql -c "SELECT count(*) FROM work_units WHERE job_id = $job AND lease_epoch > 1")
peak=$(memory_peak)
check_job
totals=$(worker_totals "$workers")
read -r stall_s resumed_s < <(stall "$paused_at" "$back_at") || die "no progress after the pause, see $OUT/progress.txt"

heaps=$(for id in $workers; do
  docker logs "$id" 2>&1 | jq -cR --argjson from "$paused_at" --argjson to "$back_at" '
    fromjson? | select(.message == "heap")
    | {t: (."@timestamp" | sub("\\.[0-9]+"; "") | fromdateiso8601), used: (.heap_used_mib | tonumber),
       max: (.heap_max_mib | tonumber)}
    | . + {during: (.t >= $from and .t <= $to)}' \
  | jq -cs '{samples: length, heap_limit_mib: (map(.max) | max), heap_peak_mib: (map(.used) | max),
      heap_peak_in_pause_mib: (map(select(.during).used) | max), samples_in_pause: (map(select(.during)) | length)}'
done | jq -cs .)
say "stalled $stall_s s, first new tiles $resumed_s s after the pause, $given_back units taken over, $totals"
say "heaps: $heaps"

result=$(jq -n "${check_args[@]}" --argjson units "$units" --argjson done_units "$done_units" \
  --argjson pause "$pause_s" --argjson stall "$stall_s" --argjson resumed "$resumed_s" \
  --argjson given_back "$given_back" --argjson totals "$totals" --argjson heaps "$heaps" --argjson peak "$peak" '
  {kind: "database_pause", workers: 3, units: $units, units_done_at_pause: $done_units,
   pause_s: $pause, workers_ended: 0, stall_s: $stall, resumed_after_s: $resumed,
   units_taken_over: $given_back, retries: $totals.retries, fenced_commits: $totals.fenced,
   heap_peak_mib: ($heaps | map(.heap_peak_mib) | max),
   heap_peak_in_pause_mib: ($heaps | map(.heap_peak_in_pause_mib) | max), heaps: $heaps}
  + '"$CHECKED"' + {memory_peak_mib: $peak}
  | .passed = ('"$CHECKS"' and $totals.workers == 3
      and ($heaps | all(.samples_in_pause > 20 and .heap_peak_mib <= .heap_limit_mib)))')

save_result
jq '{pause_s, stall_s, resumed_after_s, units_taken_over, retries, fenced_commits, heap_peak_mib,
  heap_peak_in_pause_mib, refetched_entries, missing_keys, extra_keys, changed_alerts, digest_match,
  open_units, bad_audits, audit_passed, tiles_proven, memory_peak_mib, passed}' <<<"$result"
[ "$(jq .passed <<<"$result")" = true ] || die "a check failed"
