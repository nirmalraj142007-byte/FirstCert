#!/usr/bin/env bash
# Three workers replay the slice from a log that sends three broken tiles: one cut off in its last
# entry, one with an entry that claims to be longer than 64 KiB, one with a certificate that is no DER.
# The server puts them over the slice, which stays as it is.
#   chaos/malformed_local.sh [--trial <tiles>]
# The job must finish, reject exactly the entries that expected.json names, and have the alerts of the
# reference everywhere else. The audit must FAIL: the signed log has other content. It has to name
# exactly these three tiles and prove all others.
# Needs a reference of the same range (chaos/reference_local.sh) in the same database. Writes
# results/raw/failure/malformed_tiles_local_<run_id>.json (a trial: build/chaos/). Exit code 1 if a check fails.
set -euo pipefail
cd "$(dirname "$0")/.."
. chaos/lib.sh
parse_args "$@"
KIND=malformed_tiles

find_range
# At a quarter, half and three quarters of the range, chosen without looking at them.
files=
for quarter in 1 2 3; do
  tile=$(printf %09d $((from_tile + tiles * quarter / 4)))
  files=$files,$SLICE/tile/data/x${tile:0:3}/x${tile:3:3}/${tile:6:3}
done
fc fixtures corrupt --from "${files#,}" --out "$OUT/replaced" >/dev/null || die "no broken tiles, see $OUT/firstcert.log"
expected=$(cat "$OUT/replaced/expected.json")
export FC_REPLACED_DIR=$PWD/$OUT/replaced
export COMPOSE_FILE=docker-compose.yml:chaos/compose.replaced.yml

start_services
find_reference
create_job
start_workers 3
finish_job "$workers"
job_s=$(sql -c "SELECT round(extract(epoch FROM finished_at - created_at)) FROM jobs WHERE job_id = $job")
units=$(sql -c "SELECT count(*) FROM work_units WHERE job_id = $job")
peak=$(memory_peak)
check_job

sql -c "SELECT entry_idx, reason FROM rejected_entries WHERE job_id = $job ORDER BY entry_idx" >"$OUT/rejected.txt"
jq -r '.tiles[] | . as $t | range(.rejected) | "\($t.first_rejected_entry + .)|\($t.reason_code)"' <<<"$expected" \
  | sort -n >"$OUT/expected.txt"
rejected_match=false
! cmp -s "$OUT/rejected.txt" "$OUT/expected.txt" || rejected_match=true

comparison=$(sql -v job="$job" -v reference="$(jq .job_id "$reference")" -v tiles="$(jq -c .tiles <<<"$expected")" \
  -f - <chaos/compare_outside.sql)
# The tiles that the audit names, and how many of each kind it counted.
named=$(grep '^problem' "$OUT/audit.txt" | grep -oE 'tile [0-9]+' | awk '{ print $2 }' | sort -n | jq -cs .)
number() { field "$1" <"$OUT/audit.txt"; }
say "rejected as expected: $rejected_match; $comparison; the audit names the tiles $named"

result=$(jq -n "${check_args[@]}" --argjson units "$units" --argjson seconds "$job_s" --argjson expected "$expected" \
  --argjson rejected_match $rejected_match --argjson comparison "$comparison" --argjson named "$named" \
  --argjson wrong "$(number tiles_wrong)" --argjson without "$(number tiles_without_root)" \
  --argjson gaps "$(number gaps)" --argjson duplicates "$(number duplicates)" --argjson peak "$peak" '
  {kind: "malformed_tiles", workers: 3, units: $units, job_s: $seconds, broken_tiles: $expected.tiles,
   rejected_expected: $expected.rejected, rejected_as_expected: $rejected_match}
  + $comparison
  + {tiles_wrong: $wrong, tiles_without_root: $without, tiles_named_by_audit: $named}
  + '"$CHECKED"' + {memory_peak_mib: $peak}
  # The audit has to fail here, and the digest may differ by the alerts of the rejected entries.
  | .passed = ($audit_ok and .rejected_as_expected and .rejected == .rejected_expected
      and .processed + .rejected == $to - $from and $gaps == 0 and $duplicates == 0
      and .alerts_different_outside == 0 and .alerts_different_inside_otherwise == 0
      and .missing_keys == .alerts_lost_with_rejected_entries and .extra_keys == 0 and .changed_alerts == 0
      and (.audit_passed | not) and .tiles_named_by_audit == ($expected.tiles | map(.tile) | sort)
      and .tiles_wrong == 1 and .tiles_without_root == 2 and .tiles_proven == .tiles - 3
      and .requests_not_found == 0)')

save_result
jq '{rejected, rejected_expected, rejected_as_expected, processed, alerts_compared_outside, alerts_different_outside,
  alerts_lost_with_rejected_entries, alerts_different_inside_otherwise, missing_keys, extra_keys, changed_alerts,
  digest_match, open_units, bad_audits, audit_passed, tiles_named_by_audit, tiles_proven, passed}' <<<"$result"
[ "$(jq .passed <<<"$result")" = true ] || die "a check failed"
