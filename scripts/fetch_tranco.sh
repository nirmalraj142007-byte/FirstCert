#!/usr/bin/env bash
# Downloads the Tranco top-1M list of one day to data/tranco/<ID>.csv.gz and prints its ID and SHA-256.
# Usage: scripts/fetch_tranco.sh 2026-12-09
set -euo pipefail

date_iso="${1:-}"
if [[ ! "$date_iso" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]]; then
  echo "usage: $0 YYYY-MM-DD" >&2
  exit 2
fi
cd "$(dirname "$0")/.."

# The API documents the date as YYYYmmdd (https://tranco-list.eu/api_documentation).
meta="$(curl -fsS --retry 3 --max-time 60 "https://tranco-list.eu/api/lists/date/${date_iso//-/}")"
field() { python3 -c 'import json,sys; print(json.loads(sys.argv[1])[sys.argv[2]])' "$meta" "$1"; }

id="$(field list_id)"
if [[ ! "$id" =~ ^[A-Z0-9]+$ ]]; then
  echo "unexpected list id" >&2
  exit 1
fi
if [[ "$(field available)" != "True" ]]; then
  echo "list $id is not available" >&2
  exit 1
fi

mkdir -p data/tranco
out="data/tranco/$id.csv.gz"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
curl -fsSL --retry 3 --max-time 600 -o "$tmp/list.csv" "https://tranco-list.eu/download/$id/1000000"

lines="$(wc -l < "$tmp/list.csv")"
if [[ "$lines" -ne 1000000 ]] || ! head -n 1 "$tmp/list.csv" | grep -Eq '^1,[a-z0-9.-]+'; then
  echo "download of $id is not a top-1M CSV ($lines lines)" >&2
  exit 1
fi

# -n leaves out name and time, so the same list always gives the same bytes and SHA-256.
gzip -9 -n < "$tmp/list.csv" > "$tmp/list.csv.gz"
mv "$tmp/list.csv.gz" "$out"
echo "id     $id"
echo "sha256 $(sha256sum "$out" | cut -d' ' -f1)"
echo "file   $out"
