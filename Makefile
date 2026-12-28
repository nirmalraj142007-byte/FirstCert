.PHONY: build test fuzz-short stress ui-check web-dev up down logs fixtures bench bench-quick results results-check script-tests demo freeze aws-up aws-pause aws-down aws-check aws-secrets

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

fixtures:
	@echo "added in a later phase"

bench:
	@echo "added in a later phase"

# 10 to 15 minutes; needs a clean commit and an otherwise idle machine.
bench-quick:
	python3 scripts/bench_quick.py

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
