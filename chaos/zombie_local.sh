#!/usr/bin/env bash
# Three workers replay the slice; when 30% of the units are done, the second one is frozen for twenty
# seconds (SIGSTOP), twice as long as a lease, and then goes on as if nothing had happened. The others
# must have taken its units over, and nothing that it writes afterwards with an old epoch may count.
#   chaos/zombie_local.sh [--trial <tiles>]
# Worker-2 notices by itself that it was away (no heartbeat for 8 s) and gives its units up, or a
# commit of it is refused (fenced). Both are counted, neither is required.
# Needs a reference of the same range (chaos/reference_local.sh) in the same database. Writes
# results/raw/failure/node_freeze_local_<run_id>.json (a trial: build/chaos/). Exit code 1 if a check fails.
set -euo pipefail
cd "$(dirname "$0")/.."
. chaos/lib.sh
parse_args "$@"
KIND=node_freeze
FREEZE_S=20

start_services
find_reference
create_job
start_workers 3
second_worker
wait_for_progress 30 "$owner"
frozen_at=$clock
done_at_freeze=$done_units
docker kill --signal=STOP "$victim" >/dev/null
frozen=$SECONDS
say "froze worker-2 ($owner) with $done_units of $units units done; it held units $held_before, the others $others"
[ "$(docker exec "$victim" cut -d ' ' -f 3 /proc/1/stat)" = T ] || die "worker-2 is not frozen"

sql -v job="$job" -v owner="$owner" -v killed_at="$frozen_at" -f - <chaos/reclaim.sql >"$OUT/reclaim.json" &
watcher=$!
sleep $((FREEZE_S - (SECONDS - frozen)))
done_at_wake=$(sql -c "SELECT count(*) FROM work_units WHERE job_id = $job AND state = 'done'")
docker kill --signal=CONT "$victim" >/dev/null
freeze_s=$((SECONDS - frozen))
say "worker-2 goes on after $freeze_s s, with $done_at_wake units done"
wait $watcher || die "the units could not be watched"
reclaim=$(cat "$OUT/reclaim.json")
say "taken over: $reclaim"

# Also the frozen one: it has to find its way back and end with exit code 0.
finish_job "$workers"
peak=$(memory_peak)
check_job

# Alerts with the old epoch or an older one that were not there yet when the unit was taken over.
late=$(sql -v held="$(jq -c .units_held <<<"$reclaim")" -f - <<'SQL'
SELECT coalesce(sum((
  SELECT count(*) FROM alerts a
  WHERE a.job_id = u.job_id AND a.log_id = u.log_id AND a.entry_idx >= u.start_idx
    AND a.entry_idx < u.end_idx AND a.epoch <= h.epoch) - h.alerts_at_takeover), 0)
FROM jsonb_to_recordset(:'held') AS h (unit_id bigint, epoch bigint, alerts_at_takeover bigint)
  JOIN work_units u USING (unit_id)
WHERE h.alerts_at_takeover IS NOT NULL;
SQL
)
# Only worker-2 was away; how it learned that it had lost its units.
docker logs "$victim" >"$OUT/victim.log" 2>&1
lost() { jq -R 'fromjson? | .message | strings' "$OUT/victim.log" | grep -c "$1" || true; }
by_itself=$(lost 'lease lost: no heartbeat')
told=$(lost 'lease lost: another worker')
fenced=$(worker_totals "$victim" | jq .fenced)
say "worker-2 gave $by_itself units up by itself, $told when its heartbeat was refused; $fenced commits were refused; $late late alerts"

result=$(jq -n "${check_args[@]}" --argjson reclaim "$reclaim" --argjson units "$units" \
  --argjson at_freeze "$done_at_freeze" --argjson at_wake "$done_at_wake" --argjson freeze "$freeze_s" \
  --argjson late "$late" --argjson by_itself "$by_itself" --argjson told "$told" \
  --argjson fenced "$fenced" --argjson peak "$peak" '
  {kind: "node_freeze", workers: 3, units: $units, units_done_at_freeze: $at_freeze,
   units_done_at_wake: $at_wake, freeze_s: $freeze}
  + $reclaim
  + {units_given_up_by_itself: $by_itself, units_given_up_after_heartbeat: $told,
     fenced_commits: $fenced, late_alerts: $late}
  + '"$CHECKED"' + {memory_peak_mib: $peak}
  | .passed = ('"$CHECKS"' and (.units_held | length) > 0 and .units_done_at_wake < $units
      and .late_alerts == 0)')

save_result
jq '{units_held: (.units_held | length), not_reclaimed, reclaim_s, units_given_up_by_itself,
  units_given_up_after_heartbeat, fenced_commits, late_alerts, refetched_entries, missing_keys,
  extra_keys, changed_alerts, digest_match, open_units, bad_audits, audit_passed, tiles_proven, passed}' <<<"$result"
[ "$(jq .passed <<<"$result")" = true ] || die "a check failed"
