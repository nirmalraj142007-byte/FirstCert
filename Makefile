SHELL := /bin/bash

.PHONY: chaos-build build test fuzz-short stress ui-check web-dev up down logs fixtures fixtures-pack reference-local kill-local outage-local zombie-local dbpause-local logfaults-local malformed-local equal-local bench bench-quick jol jfr-local eval-count results results-check script-tests demo freeze aws-up aws-pause aws-down aws-check aws-secrets

build:
	./gradlew build

test:
	./gradlew test

fuzz-short:
	./gradlew fuzzTest -PjqwikTries=10000

stress:
	./gradlew stressTest

ui-check:
	scripts/ui_check.sh

web-dev:
	cd web && npm run dev

# The image records the commit it was built from; jobs carry it.
up: export FC_GIT_SHA = $(shell git rev-parse HEAD)$(shell test -z "$$(git status --porcelain --untracked-files=no)" || echo -dirty)

# The replay exits when done, which `up --wait` can report as a failure; run it in the foreground.
up:
	docker compose build
	docker compose up -d --wait postgres
	docker compose run --rm replay-fixtures
	docker compose up -d --wait --no-deps api

down:
	docker compose down

logs:
	docker compose logs -f

# Two hours of the Let's Encrypt log, as the log sends them: 1.2 GB, about 15 minutes. Goes on after
# an interruption. fixtures/slice is not in git.
FIXTURE_LOG := sycamore2027h1

fixtures:
	./gradlew -q :app:installDist
	app/build/install/firstcert/bin/firstcert fixtures fetch --log $(FIXTURE_LOG) \
		--from 2026-12-31T10:00:00Z --to 2026-12-31T12:00:00Z --out fixtures/slice/$(FIXTURE_LOG)

# For a release later; one file there may have 2 GB at most. Put together again with
# cat build/fixtures-slice.tar.zst.* | zstd -d | tar -x -C fixtures
FIXTURE_PART := 1900M

fixtures-pack:
	@command -v zstd >/dev/null || { echo "fixtures-pack needs zstd" >&2; exit 1; }
	@test -f fixtures/slice/$(FIXTURE_LOG)/range.json || { echo "run make fixtures first" >&2; exit 1; }
	mkdir -p build
	rm -f build/fixtures-slice.tar.zst.*
	set -o pipefail; tar -c -C fixtures --exclude='*.tmp' --sort=name slice | zstd -q -T0 \
		| split -b $(FIXTURE_PART) -d - build/fixtures-slice.tar.zst.

# Replays of the slice in Compose. The image and the host's command line come from the same commit.
chaos-build: export FC_GIT_SHA = $(shell git rev-parse HEAD)$(shell test -z "$$(git status --porcelain --untracked-files=no)" || echo -dirty)

chaos-build:
	./gradlew -q :app:installDist
	docker compose build api

# One worker over the slice; kill-local compares with it.
reference-local: chaos-build
	chaos/reference_local.sh

# Three workers over the slice, the second one killed in the middle.
kill-local: chaos-build
	chaos/kill_local.sh

# Three workers over the slice, the log is away for three minutes.
outage-local: chaos-build
	chaos/log_outage_local.sh

# Three workers, the second one frozen for 20 seconds.
zombie-local: chaos-build
	chaos/zombie_local.sh

# Three workers, PostgreSQL stands still for 30 seconds.
dbpause-local: chaos-build
	chaos/dbpause_local.sh

# Three workers and a slow log that refuses every fifth request, and everything for a minute.
# FAULT_TILES: how much of the slice. Needs chaos/reference_local.sh --tiles of the same number once.
FAULT_TILES := 1800

logfaults-local: chaos-build
	chaos/logfaults_local.sh --tiles $(FAULT_TILES)

# Three workers and a log that sends three broken tiles.
malformed-local: chaos-build
	chaos/malformed_local.sh

# The same work with one worker of 8 CPUs and 4 GB and with four of 2 CPUs and 1 GB, three times
# each, in turns. About 10 minutes; needs 6 GB of free memory and an otherwise idle machine.
equal-local: chaos-build
	chaos/equal_resources_local.sh

# Every path, engine and size. Needs a clean commit, 5 GB of free memory and an otherwise idle
# machine, for about an hour.
bench:
	python3 scripts/bench.py

# Exact matches only, 10 to 15 minutes.
bench-quick:
	python3 scripts/bench.py --quick

# Memory of the index and of hash maps, with normal and with compact object headers.
jol:
	python3 scripts/jol_report.py

# Replays the slice with Java Flight Recorder. The recording stays in build/: it is never committed.
jfr-local:
	./gradlew -q :app:installDist :bench:jmhJar
	scripts/jfr_local.sh

# Listings of each feed since January, as totals only; adds a row to docs/STATE.md.
eval-count:
	./gradlew -q :app:installDist
	scripts/eval_count.sh

# Python 3.12 with the pinned matplotlib, from uv if there is one.
RESULTS_VENV := build/results-venv

$(RESULTS_VENV)/.installed: scripts/requirements.txt
	rm -rf $(RESULTS_VENV)
	if command -v uv >/dev/null; then \
		uv venv -q --python 3.12 $(RESULTS_VENV) \
		&& uv pip install -q --python $(RESULTS_VENV)/bin/python -r scripts/requirements.txt; \
	else \
		python3.12 -m venv $(RESULTS_VENV) \
		&& $(RESULTS_VENV)/bin/pip install -q -r scripts/requirements.txt; \
	fi
	touch $@

# Every summary and chart, from the raw outputs in results/raw.
results: $(RESULTS_VENV)/.installed
	$(RESULTS_VENV)/bin/python scripts/regen.py

results-check: $(RESULTS_VENV)/.installed
	$(RESULTS_VENV)/bin/python scripts/regen.py --check

# Tests of the poller and of results-check.
script-tests: $(RESULTS_VENV)/.installed
	$(RESULTS_VENV)/bin/python -m unittest discover -s scripts

demo:
	@echo "added in a later phase"

# Run by the owner, once, at the end of phase 11. After it, `EvalGuard` refuses to evaluate if the
# matcher, the configuration, the watchlists or the phishing_catcher port differ from the tag. The
# index file named in the tag (build/index/watchlist-v1.fcix, private) has to be kept.
freeze:
	@test -z "$$(git status --porcelain)" || { echo "freeze: the working tree is not clean" >&2; exit 1; }
	./gradlew -q :app:installDist
	message="$$(FC_INDEX_DIR=build/index app/build/install/firstcert/bin/firstcert freeze-message)" \
		&& git tag -a frozen-v1 -m "$$message" \
		&& git push origin frozen-v1

# AWS: the scripts use the profile "firstcert" and act only on resources tagged app=firstcert.
aws-secrets:
	scripts/aws-secrets.sh

aws-up:
	scripts/aws-up.sh

aws-pause:
	scripts/aws-pause.sh

aws-down:
	scripts/aws-down.sh

aws-check:
	scripts/aws-check.sh
