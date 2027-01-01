#!/usr/bin/env bash
# Replays the slice of make fixtures with Java Flight Recorder, and checks that the alerts are those
# of the reference.
#   scripts/jfr_local.sh
# Writes results/raw/jfr/<run_id>.json, -allocation-by-site.txt, -gc-pauses.txt, -hot-methods.txt and
# -allocations.csv. The recording stays in build/jfr: a recording holds the
# environment of its process, and so the password of the database. That event is switched off here,
# but .jfr files are never committed or sent all the same.
# The tiles come from a fixture server of its own process, so that only the replay is recorded.
set -euo pipefail
cd "$(dirname "$0")/.."
. chaos/lib.sh
OUT=build/jfr/$(date -u +%Y%m%dT%H%M%SZ)-$$
DIR=results/raw/jfr
PORT=18081
INDEX=build/index/watchlist-v1.fcix
JAR=bench/build/libs/bench-0.1.0-jmh.jar

for tool in docker jq jfr; do command -v $tool >/dev/null || die "$tool is missing"; done
[ -f .env ] || die "copy .env.example to .env first"
[ -f "$SLICE/range.json" ] || die "run make fixtures first"
[ -z "$(git status --porcelain --untracked-files=no)" ] || die "commit first: a result needs a clean commit"
git_sha=$(git rev-parse HEAD)
[ -z "$(ids "${MINE[@]}")" ] || die "there are containers of ${MINE[*]}; remove them first"
mkdir -p "$DIR"
prepare_database
trap 'kill ${server:-} 2>/dev/null; cleanup' EXIT
if [ ! -f "$INDEX" ]; then
  app/build/install/firstcert/bin/firstcert index build --watchlist data/watchlist/watchlist-v1.json \
    --out "$(dirname "$INDEX")" >"$OUT/index.log" 2>&1 || die "no index, see $OUT/index.log"
fi
start_database
JAVA_OPTS=-Xmx128m app/build/install/firstcert/bin/firstcert fixture-server --dir fixtures/slice \
  --port $PORT >"$OUT/server.log" 2>&1 &
server=$!
for _ in $(seq 50); do
  ! curl -fsS "http://localhost:$PORT/healthz" >/dev/null 2>&1 || break
  sleep 0.2
done

from_tile=$(jq .first_tile "$SLICE/range.json")
to_tile=$(jq .end_tile "$SLICE/range.json")
TRIAL_TILES=0
REFERENCES=results/raw/reference
find_reference
run_id=$(date -u +%Y%m%dT%H%M%SZ)-$(od -An -N3 -tx1 /dev/urandom | tr -d ' ')
recording=$OUT/$run_id.jfr
say "replaying $((to_tile - from_tile)) tiles, recording to $recording"
started=$SECONDS
job=$(FC_LOG_BASE_URL=http://localhost:$PORT/ \
  JAVA_OPTS="-Xmx2g -XX:StartFlightRecording:settings=profile,filename=$recording,maxsize=2g,jdk.InitialEnvironmentVariable#enabled=false,jdk.InitialSystemProperty#enabled=false" \
  fc replay --source http --log $LOG --from-tile "$from_tile" --to-tile "$to_tile" --index "$INDEX" \
  --sink jdbc | field job) || die "the replay failed, see $OUT/firstcert.log"
seconds=$((SECONDS - started))
report=$(fc digest --job "$job" --reference "$reference") || die "the digest failed, see $OUT/firstcert.log"
match=$(field digest_match <<<"$report")
say "job $job in $seconds s, digest equal to the reference: $match"
[ "$match" = true ] || die "the alerts differ from $reference"

[ "$(jfr print --events jdk.InitialEnvironmentVariable "$recording" | wc -l)" = 0 ] \
  || die "the recording has environment variables"
head="# run_id: $run_id, env: local, git_sha: $git_sha"
for view in allocation-by-site gc-pauses hot-methods; do
  { echo "$head"; jfr view --width 160 --truncate beginning "$view" "$recording"; } >"$DIR/$run_id-$view.txt"
done
java -cp "$JAR" firstcert.bench.JfrAllocations "$recording" "$run_id" local "$git_sha" >"$DIR/$run_id-allocations.csv"
jq -n --arg run_id "$run_id" --arg git_sha "$git_sha" --arg digest "$(field digest <<<"$report")" \
  --arg reference "$(basename "$reference" .json)" --argjson seconds "$seconds" \
  --argjson entries "$(field entries <<<"$report")" --argjson alerts "$(field alerts <<<"$report")" \
  '{run_id: $run_id, env: "local", git_sha: $git_sha, kind: "jfr", reference_run_id: $reference,
    entries: $entries, seconds: $seconds, alerts: $alerts, digest: $digest, digest_match: true}' \
  >"$DIR/$run_id.json"

# Only text is committed. None of it may hold the password or a path of the home directory.
for file in "$DIR/$run_id"[-.]*; do
  ! grep -qF -e "$db_password" -e "$HOME" "$file" || die "$file holds something private: do not commit it"
done
say "wrote $DIR/$run_id.json and its summaries"
