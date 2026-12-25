#!/usr/bin/env bash
# Checks that nothing of FirstCert still costs compute, and appends a row to the "AWS sessions"
# table of docs/STATE.md. Only resources tagged app=firstcert can fail the check; others are
# listed. The row holds no ID or address.
set -euo pipefail
# shellcheck source=scripts/aws-common.sh
source "$(dirname "$0")/aws-common.sh"
cd "$(dirname "$0")/.."
require_login

ours=("Name=tag:app,Values=firstcert")
result=PASS

# check <label> <ids of ours> <ids of all>
check() {
  local label=$1 n verdict id others=()
  n=$(wc -w <<<"$2")
  for id in $3; do
    [[ " $(tr -s '[:space:]' ' ' <<<"$2") " == *" $id "* ]] || others+=("$id")
  done
  if ((n == 0)); then
    verdict=PASS
  else
    verdict=FAIL
    result=FAIL
  fi
  echo "$verdict  $label tagged app=firstcert = $n"
  if ((${#others[@]})); then
    echo "      info: ${#others[@]} other (not FirstCert): ${others[*]}"
  fi
}

# A failing aws call stops the script: an error must never count as zero.
running=("Name=instance-state-name,Values=pending,running,stopping,shutting-down")
a=$(aws ec2 describe-instances --filters "${running[@]}" "${ours[@]}" \
  --query 'Reservations[].Instances[].InstanceId' --output text)
b=$(aws ec2 describe-instances --filters "${running[@]}" \
  --query 'Reservations[].Instances[].InstanceId' --output text)
check "running instances" "$a" "$b"

a=$(aws ec2 describe-volumes --filters Name=status,Values=available "${ours[@]}" \
  --query 'Volumes[].VolumeId' --output text)
b=$(aws ec2 describe-volumes --filters Name=status,Values=available \
  --query 'Volumes[].VolumeId' --output text)
check "unattached EBS volumes" "$a" "$b"

a=$(aws ec2 describe-addresses --filters "${ours[@]}" \
  --query 'Addresses[].AllocationId' --output text)
b=$(aws ec2 describe-addresses --query 'Addresses[].AllocationId' --output text)
check "Elastic IPs" "$a" "$b"

a=$(aws ec2 describe-snapshots --owner-ids self --filters "${ours[@]}" \
  --query 'Snapshots[].SnapshotId' --output text)
b=$(aws ec2 describe-snapshots --owner-ids self --query 'Snapshots[].SnapshotId' --output text)
check "snapshots owned by self" "$a" "$b"

# For the table: the session of the control instance, from its last start to its last stop.
row=$(aws ec2 describe-instances --filters "${ours[@]}" \
  Name=instance-state-name,Values=pending,running,stopping,stopped \
  --query 'Reservations[].Instances[].[InstanceType,State.Name,LaunchTime,StateTransitionReason]' \
  --output json)
python3 -I - "$row" "$result" docs/STATE.md <<'PY'
import datetime as dt, json, re, sys

instances, result, path = json.loads(sys.argv[1]), sys.argv[2], sys.argv[3]
now = dt.datetime.now(dt.timezone.utc)
fmt = lambda t: t.strftime("%H:%M UTC")
date, start, end, what = now.strftime("%Y-%m-%d"), "-", "-", "0"
if instances:
    started = min(dt.datetime.fromisoformat(i[2]).astimezone(dt.timezone.utc) for i in instances)
    stops = [re.search(r"\((\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) GMT\)", i[3] or "") for i in instances]
    date, start = started.strftime("%Y-%m-%d"), fmt(started)
    if all(stops):
        stopped = dt.datetime.strptime(max(m[1] for m in stops), "%Y-%m-%d %H:%M:%S")
        end = fmt(stopped)
    what = ", ".join(f"{i[0]} ({i[1]})" for i in instances)
row = f"| {date} | {start} | {end} | {what} | {result} |\n"

lines = open(path, encoding="utf-8").readlines()
head = next(n for n, line in enumerate(lines) if line.startswith("## AWS sessions"))
last = head + 1
while last < len(lines) and not lines[last].startswith("|"):
    last += 1
while last < len(lines) and lines[last].startswith("|"):
    last += 1
lines.insert(last, row)
open(path, "w", encoding="utf-8").writelines(lines)
PY
echo "Recorded in docs/STATE.md: $result"
[[ $result == PASS ]]
