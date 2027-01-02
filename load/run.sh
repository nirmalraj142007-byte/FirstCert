#!/usr/bin/env bash
# Runs a k6 script against the API in Compose, from a container whose address is on the allowlist of
# the rate limiter. The API container is started anew with that allowlist, and without it at the end.
#   load/run.sh alerts [smoke|rate_10|rate_50|rate_100|all] [duration]
#   load/run.sh cluster [duration]
#   load/run.sh limit          41 requests at once from this machine, which has a limit
# Needs the database of make up with alerts in it. Writes results/raw/load/<name>_<run_id>.json;
# a smoke run only build/load/. Exit code 1 if a threshold is missed.
set -euo pipefail
cd "$(dirname "$0")/.."

K6=grafana/k6:1.8.3@sha256:2cd9cd09e4119340a122aaf06f30cf3009c19db23b87954909fba0d3eda58e08
NETWORK=firstcert_load
API_IP=10.231.77.2
K6_IP=10.231.77.3
OUT=build/load
what=${1:?what to run: alerts, cluster or limit}
mkdir -p "$OUT"

if [ "$what" = limit ]; then
  # One after another they would take more than two seconds and never reach the limit.
  seq 41 | xargs -P 41 -I{} curl -s -o /dev/null -w '%{http_code}\n' "${BASE_URL:-http://localhost:8080}/api/stats" \
    | sort | uniq -c
  exit
fi

case "$what" in
  alerts) scenario=${2:-smoke}; duration=${3:-5m}; name=alerts_$scenario ;;
  cluster) scenario=; duration=${2:-5m}; name=cluster ;;
  *) echo "unknown: $what" >&2; exit 1 ;;
esac

start_api() {
  FC_RATE_ALLOWLIST=$1 docker compose up -d --wait --no-deps api
}
cleanup() {
  trap - EXIT INT TERM
  docker network disconnect -f "$NETWORK" firstcert-api-1 2>/dev/null || true
  docker network rm "$NETWORK" >/dev/null 2>&1 || true
  start_api "" 2>/dev/null
}
trap cleanup EXIT
trap 'exit 130' INT TERM

start_api "$K6_IP/32"
docker network create --subnet 10.231.77.0/29 "$NETWORK" >/dev/null
docker network connect --ip "$API_IP" "$NETWORK" firstcert-api-1
# The results name the commit of the server that answers.
sha=$(docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' firstcert-api-1 | sed -n 's/^FC_GIT_SHA=//p')

status=0
docker run --rm --network "$NETWORK" --ip "$K6_IP" --user "$(id -u):$(id -g)" \
  -v "$PWD/load:/load:ro" -v "$PWD/$OUT:/out" "$K6" run --quiet --no-usage-report \
  -e BASE_URL="http://$API_IP:8080" -e K6_SCENARIO="$scenario" -e DURATION="$duration" -e DAYS="${DAYS:-}" \
  --summary-export "/out/$name.json" "/load/$what.js" || status=$?
[ -f "$OUT/$name.json" ] || exit "$status"

if [ "$scenario" != smoke ]; then
  jq --arg kind "load_$what" --arg scenario "$scenario" --arg duration "$duration" \
    --argjson passed "$([ $status = 0 ] && echo true || echo false)" \
    '{kind: $kind, scenario: $scenario, duration: $duration, passed: $passed} + .' \
    "$OUT/$name.json" | FC_GIT_SHA=$sha app/build/install/firstcert/bin/firstcert save-result --kind load --name "$name" 2>/dev/null
fi
exit "$status"
