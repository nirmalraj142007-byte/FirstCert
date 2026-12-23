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

# selfcheck exits when done, which `up --wait` can report as a failure; run it in the foreground.
up:
	docker compose build
	docker compose up -d --wait postgres
	docker compose run --rm selfcheck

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

aws-up:
	@echo "added in a later phase"

aws-pause:
	@echo "added in a later phase"

aws-down:
	@echo "added in a later phase"

aws-check:
	@echo "added in a later phase"

aws-secrets:
	@echo "added in a later phase"
