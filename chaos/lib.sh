# Shared by the scripts in this directory, which source it from the root of the repository.
# They use the Compose project of this repository and its database, add a job of their own to it,
# never delete a job or a volume, and at the end remove only the containers they have started.

export COMPOSE_PROFILES=workers
LOG=sycamore2027h1
SLICE=fixtures/slice/$LOG
OUT=build/chaos/$(date -u +%Y%m%dT%H%M%SZ)-$$
TRIAL_TILES=0
MINE=(worker fixture-log index)

say() { echo "[$(date -u +%H:%M:%S)] $*" >&2; }
die() { say "FAILED: $*"; exit 1; }

# --trial <tiles>: only the first tiles of the slice, and results under build/chaos/.
parse_args() {
  while [ $# -gt 0 ]; do
    case "$1" in
      --trial) TRIAL_TILES=${2:?--trial needs a number of tiles}; shift 2 ;;
      *) die "unknown option $1" ;;
    esac
  done
  [[ $TRIAL_TILES =~ ^[0-9]+$ ]] || die "--trial needs a number of tiles"
  REFERENCES=results/raw/reference
  [ "$TRIAL_TILES" = 0 ] || REFERENCES=build/chaos/reference
}

# The firstcert command line on this machine, on the database in Compose.
fc() {
  FC_ENV=local FC_DB_URL=jdbc:postgresql://localhost:5432/firstcert FC_DB_USER="$db_user" \
    FC_DB_PASSWORD="$db_password" app/build/install/firstcert/bin/firstcert "$@" 2>>"$OUT/firstcert.log"
}

sql() {
  docker compose exec -T postgres psql -U "$db_user" -d firstcert -XAtq -v ON_ERROR_STOP=1 "$@"
}

ids() { docker compose ps -aq "$@"; }

# A number that the fixture server has counted since it started.
stat() {
  docker compose exec -T fixture-log curl -fsS http://localhost:8081/stats | awk -v k="$1" '$1 == k { print $2 }'
}

# The value of a line "key<TAB>value" on standard input.
field() { awk -F '\t' -v k="$1" '$1 == k { print $2 }'; }

cleanup() {
  local status=$? id
  trap - EXIT INT TERM
  set +e
  [ -z "${sampler:-}" ] || { kill "$sampler"; wait "$sampler"; } 2>/dev/null
  for id in $(ids "${MINE[@]}"); do
    docker logs "$id" >"$OUT/$(docker inspect -f '{{.Name}}' "$id" | tr -d /).log" 2>&1
    docker rm -f "$id" >/dev/null
  done
  case "${postgres_was:-running}" in
    absent) for id in $(ids postgres); do docker stop -t 30 "$id" >/dev/null; docker rm "$id" >/dev/null; done ;;
    stopped) docker compose stop postgres 2>/dev/null ;;
  esac
  [ "${network_was:-present}" = present ] || docker network rm firstcert_default >/dev/null 2>&1
  say "containers of this run removed, volumes and jobs kept; logs are in $OUT"
  exit "$status"
}

# Reads the login of the database, remembers what is running, and cleans up at the end.
prepare_database() {
  # As Compose reads .env. Never printed.
  db_user=$(docker compose config --format json | jq -r .services.worker.environment.FC_DB_USER)
  db_password=$(docker compose config --format json | jq -r .services.worker.environment.FC_DB_PASSWORD)

  mkdir -p "$OUT"
  if [ -z "$(ids postgres)" ]; then
    postgres_was=absent
  elif [ -z "$(docker compose ps -q --status running postgres)" ]; then
    postgres_was=stopped
  else
    postgres_was=running
  fi
  network_was=present
  docker network inspect firstcert_default >/dev/null 2>&1 || network_was=absent
  trap cleanup EXIT
  trap 'exit 130' INT TERM
}

start_database() {
  docker compose up -d --wait --no-recreate postgres 2>>"$OUT/compose.log" || die "postgres did not start"
}

# Starts the database, the fixture server and, if there is none yet, builds the shared index.
start_services() {
  local tool sha image_sha
  for tool in docker jq; do command -v $tool >/dev/null || die "$tool is missing"; done
  [ -f .env ] || die "copy .env.example to .env first"
  [ -f "$SLICE/range.json" ] || die "run make fixtures first"
  [ -x app/build/install/firstcert/bin/firstcert ] || die "run ./gradlew :app:installDist first"
  sha=$(git rev-parse HEAD)
  [ -z "$(git status --porcelain --untracked-files=no)" ] || sha=$sha-dirty
  image_sha=$(docker image inspect firstcert:local -f '{{range .Config.Env}}{{println .}}{{end}}' | sed -n 's/^FC_GIT_SHA=//p')
  [ "$sha" = "$image_sha" ] || die "the image is of commit ${image_sha:-unknown}, not $sha: run make chaos-build"
  [ "$TRIAL_TILES" != 0 ] || [[ $sha != *-dirty ]] || die "commit first: a result needs a clean commit"
  [ -z "$(ids "${MINE[@]}")" ] || die "there are containers of ${MINE[*]} already; remove them first"

  prepare_database
  say "starting the database and the fixture server, looking for the index"
  start_database
  docker compose up -d --wait --no-deps fixture-log 2>>"$OUT/compose.log" || die "fixture-log did not start"
  docker compose run --rm -T --no-deps index >"$OUT/index.log" 2>&1 || die "no index, see $OUT/index.log"

  from_tile=$(jq .first_tile "$SLICE/range.json")
  to_tile=$(jq .end_tile "$SLICE/range.json")
  [ "$TRIAL_TILES" = 0 ] || to_tile=$((from_tile + TRIAL_TILES))
  tiles=$((to_tile - from_tile))
}

create_job() {
  job=$(fc job create --log $LOG --from-tile "$from_tile" --to-tile "$to_tile" | field job)
  [ -n "$job" ] || die "no job was created, see $OUT/firstcert.log"
  say "job $job: $tiles tiles, $((tiles * 256)) entries"
}

# Starts so many workers on the job, and a sampler of the memory that all containers use.
start_workers() {
  requests_before=$(stat data_tile_requests)
  not_found_before=$(stat not_found)
  FC_JOB=$job docker compose up -d --no-deps --scale worker="$1" worker 2>>"$OUT/compose.log" \
    || die "the workers did not start"
  workers=$(ids worker)
  (
    while true; do
      # shellcheck disable=SC2046
      docker stats --no-stream --format '{{.Name}} {{.MemUsage}}' $(ids worker fixture-log postgres) 2>/dev/null \
        | awk '{ v = $2 + 0; if ($2 ~ /GiB/) v *= 1024; sum += v; line = line " " $1 "=" int(v) } END { print int(sum) line }'
    done
  ) >"$OUT/memory.txt" &
  sampler=$!
}

# The most that all containers used together, in MiB, without file cache.
memory_peak() { sort -n "$OUT/memory.txt" | tail -1 | cut -d ' ' -f 1; }

# Waits until the job is finished and the workers in $1 have ended with exit code 0.
finish_job() {
  local deadline=$((SECONDS + 1800)) id code
  until [ "$(sql -c "SELECT finished_at IS NOT NULL FROM jobs WHERE job_id = $job")" = t ]; do
    [ $SECONDS -lt $deadline ] || die "job $job is not finished after 30 minutes"
    # shellcheck disable=SC2086
    [ "$(docker inspect -f '{{.State.Running}}' $1 | grep -c true)" != 0 ] || die "no worker is left, job $job is not finished"
    sleep 1
  done
  for id in $1; do
    code=$(timeout 60 docker wait "$id") || die "a worker does not end"
    [ "$code" = 0 ] || die "worker ${id:0:12} ended with exit code $code"
  done
  requests=$(($(stat data_tile_requests) - requests_before))
  not_found=$(($(stat not_found) - not_found_before))
  say "job $job is finished; $requests tiles were requested, the range has $tiles"
}

# The newest reference of this range.
find_reference() {
  local file
  reference=
  # shellcheck disable=SC2045
  for file in $(ls -r "$REFERENCES"/*.json 2>/dev/null); do
    if jq -e --arg log $LOG --argjson from $((from_tile * 256)) --argjson to $((to_tile * 256)) \
      '.range == [{log: $log, from: $from, to: $to}]' "$file" >/dev/null; then
      reference=$file
      return
    fi
  done
  die "there is no reference of this range; run chaos/reference_local.sh first"
}

# Compares the finished job with the reference and audits it. A failed audit is saved like a passed
# one; the test fails later. Sets check_args for jq, which CHECKED and CHECKS need.
check_job() {
  local report audits audit_file
  report=$(fc digest --job "$job" --reference "$reference") || die "the digest failed, see $OUT/firstcert.log"
  echo "$report" >"$OUT/digest.txt"
  value() { field "$1" <"$OUT/digest.txt"; }
  audits=results/raw/audit
  [ "$TRIAL_TILES" = 0 ] || audits=$OUT
  fc audit --job "$job" --source fixtures --fixtures-dir "$(dirname "$SLICE")" --save --out "$audits" \
    >"$OUT/audit.txt" || true
  audited() { field "$1" <"$OUT/audit.txt"; }
  audit_file=$(audited saved)
  [ -f "$audit_file" ] || die "the audit has no result, see $OUT/firstcert.log"
  cat "$OUT/audit.txt" >&2
  check_args=(
    --arg log "$LOG" --argjson from "$((from_tile * 256))" --argjson to "$((to_tile * 256))"
    --arg reference "$(basename "$reference" .json)" --argjson job "$job"
    --argjson requests "$requests" --argjson not_found "$not_found" --argjson tiles "$tiles"
    --argjson alerts "$(value alerts)" --arg digest "$(value digest)"
    --argjson match "$(value digest_match)" --argjson missing "$(value missing_keys)"
    --argjson extra "$(value extra_keys)" --argjson changed "$(value changed_alerts)"
    --argjson open "$(value open_units)" --argjson bad "$(value bad_audits)"
    --argjson processed "$(value processed)" --argjson rejected "$(value rejected)"
    --argjson audit_ok "$(value audit_ok)"
    --arg audit "$(basename "$audit_file" .json)" --argjson audit_passed "$(jq .passed "$audit_file")"
    --argjson proven "$(audited tiles_proven)" --argjson root_ok "$(audited root_ok_units)")
}

# jq: what check_job found, and whether nothing is lost, changed or unproven.
# shellcheck disable=SC2016,SC2034
CHECKED='{job_id: $job, range: [{log: $log, from: $from, to: $to}], reference_run_id: $reference,
  tile_requests: $requests, tiles: $tiles, requests_not_found: $not_found,
  refetched_entries: (($requests - $tiles) * 256),
  alerts: $alerts, digest: $digest, digest_match: $match, missing_keys: $missing,
  extra_keys: $extra, changed_alerts: $changed, open_units: $open, bad_audits: $bad,
  processed: $processed, rejected: $rejected,
  audit_run_id: $audit, audit_passed: $audit_passed, tiles_proven: $proven, root_ok_units: $root_ok}'
# shellcheck disable=SC2016,SC2034
CHECKS='.digest_match and .missing_keys == 0 and .extra_keys == 0 and .changed_alerts == 0
  and $audit_ok and $audit_passed and $proven == $tiles and $root_ok == $units
  and .requests_not_found == 0 and .refetched_entries >= 0'

# Saves $result under this name; that of a trial stays in build/chaos/.
save_failure() {
  if [ "$TRIAL_TILES" = 0 ]; then
    fc save-result --kind failure --name "$1" <<<"$result"
  else
    echo "$result" >"$OUT/$1.json"
  fi
}
