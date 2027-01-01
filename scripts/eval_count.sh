#!/usr/bin/env bash
# Counts the domains that the evaluation set can get so far (`eval count`): brings the public data
# branch, the private feed store and the history of OpenPhish up to date, writes totals to
# results/raw/eval_count/ and adds a line to "Evaluation counts" in docs/STATE.md.
#   scripts/eval_count.sh [since, default 2027-01-01]
# The checkouts are private and stay under build/. Needs access to firstcert-feeds.
set -euo pipefail
cd "$(dirname "$0")/.."
since=${1:-2027-01-01}
DIR=build/eval-count
PUBLIC=https://github.com/nirmalraj142007-byte/firstcert.git
PRIVATE=https://github.com/nirmalraj142007-byte/firstcert-feeds.git
OPENPHISH=https://github.com/openphish/public_feed.git

[ -x app/build/install/firstcert/bin/firstcert ] || { echo "run ./gradlew :app:installDist first" >&2; exit 1; }
mkdir -p $DIR

# The newest commit of a branch, in a checkout of its own.
checkout() {
  [ -d "$DIR/$1/.git" ] || git clone -q --single-branch --branch "$3" "$2" "$DIR/$1"
  git -C "$DIR/$1" fetch -q origin "$3"
  git -C "$DIR/$1" checkout -q --detach FETCH_HEAD
}
checkout pub $PUBLIC data
checkout priv $PRIVATE main
checkout openphish $OPENPHISH main
python3 scripts/openphish_history.py --repo $DIR/openphish --commit HEAD --out $DIR/openphish.tsv >/dev/null

# Until the newest poll of either store. PhishStats and OpenPhish publish later than they list, so
# the last hours are never complete and the rate comes out too low rather than too high.
until=$(tail -qn 1 $DIR/pub/data/polls.csv $DIR/priv/data/polls.csv | cut -d , -f 2 | sort | tail -1)
report=$(FC_ENV=local app/build/install/firstcert/bin/firstcert eval count --since "$since" --until "$until" \
  --feeds-public $DIR/pub --feeds-private $DIR/priv --openphish $DIR/openphish.tsv 2>$DIR/eval_count.log) \
  || { tail -5 $DIR/eval_count.log >&2; exit 1; }
echo "$report"
echo "feeds: data $(git -C $DIR/pub rev-parse --short HEAD), firstcert-feeds $(git -C $DIR/priv rev-parse --short HEAD), OpenPhish $(git -C $DIR/openphish rev-parse --short HEAD)"
python3 -I - "$(sed -n 's/^saved\t//p' <<<"$report")" docs/STATE.md <<'PY'
import json, sys

doc = json.load(open(sys.argv[1]))
cells = [f"{doc['since'][:10]} to {doc['until'][:16]}", f"{doc['days']:.2f}"]
for group in ("main_group", "cert_polska_only"):
    g = doc[group]
    cells += [f"{g[k]} ({g[k + '_per_day']:.0f})" for k in ("own", "hosting")]
row = "| " + " | ".join(cells + [doc["run_id"]]) + " |\n"
lines = open(sys.argv[2], encoding="utf-8").readlines()
head = next(n for n, line in enumerate(lines) if line.startswith("## Evaluation counts"))
last = next(n for n in range(head, len(lines)) if lines[n].startswith("|"))
while last < len(lines) and lines[last].startswith("|"):
    last += 1
lines.insert(last, row)
open(sys.argv[2], "w", encoding="utf-8").writelines(lines)
PY
