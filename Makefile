.PHONY: build test fuzz-short stress ui-check web-dev up down logs fixtures bench results demo aws-up aws-pause aws-down aws-check aws-secrets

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

results:
	@echo "added in a later phase"

demo:
	@echo "added in a later phase"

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
