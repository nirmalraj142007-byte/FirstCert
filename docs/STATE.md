# State

Current phase: 1 done. Next: phase 2.

## Phases done
- 0a: Gradle 9.9.4 wrapper, version catalog, modules core/ct/app/bench, Error Prone + NullAway + Spotless, test tasks (`test`/`stressTest`/`fuzzTest`), CLI `firstcert version|selfcheck`, `Config.fromEnv`, JSON logback, CI with secret scan (R59, R83).
- 0b: Dockerfile (3 stages, non-root), docker-compose (postgres 17 + selfcheck), Makefile, `scripts/ui_check.sh`, lean React app in `web/`, CI ui-check step, preregistration.md, Apache-2.0 LICENSE, frontend rules in agent files (R67, R73, R74, R75).
- 1: module ct (package firstcert.ct): `LogList` (Chrome v3 `tiled_logs`, candidates by date), `Checkpoint` (signed-note parse, no verification), `TileClient` (checkpoint + data tiles, tlog-tiles index paths, gzip, 2 MiB cap, 404/429/5xx/timeout exceptions, no retries, no redirects), `LeafDecoder` (TileLeaf framing, RFC 6962 leaf hash, 64 KiB entry cap, `Rejected` records), `Dedupe.dedupeKey` (SHA-256 of issuer DN DER + serial). Fixtures from Let's Encrypt Sycamore2027h1 (5 full + 1 partial data tile, level-0 hash tiles, checkpoint). `data/ct/log_list.json` committed. CLI: `logs candidates`, `logs growth`, `tail --once`. Log choice and spec notes in docs/logs.md (R1, R10, R32, R51).

## Commands
- `make build` / `make test` / `make fuzz-short` (jqwik 10000 tries) / `make stress`
- `make ui-check`: `web/` npm ci, typecheck, lint, test, build (also runs in CI)
- `make web-dev`: Vite dev server; proxies /api, /healthz, /readyz to localhost:8080
- `make up` / `make down` / `make logs`: Docker Compose (copy `.env.example` to `.env` first; `.env` is gitignored)
- `./gradlew :app:run --args="logs candidates --at 2027-03-19"`: tiled logs usable at a date
- `./gradlew :app:run --args="tail --once --log sycamore2027h1"`: newest full tile, one line per entry (index, timestamp, type)
- `./gradlew :app:run --args="logs growth --minutes 60"`: checkpoint of every candidate each 60 s; writes `results/raw/log_growth/<run_id>.csv` and `<run_id>.summary.json`
- CLI logs (JSON) go to stderr; command output goes to stdout
- `fixtures bench results demo aws-up aws-pause aws-down aws-check aws-secrets`: placeholders, print "added in a later phase"

## Gates
| day | date | planned h | actual h | gate | status |
|-----|------|-----------|----------|------|--------|
| 1 | 2026-12-19 / 2026-12-21 | 2.5 | 3.0 | 0a + 0b: build, CI, React shell, make up, pre-registration | pass |

## AWS sessions
| date | start | end | instances | checklist result |
|------|-------|-----|-----------|------------------|

## Open issues
- The second log is provisional (parcelyard2027h1). A 60-minute `logs growth` run was started right after the phase-1 commit. Read `selection.other` in its `results/raw/log_growth/<run_id>.summary.json`, update docs/logs.md if it differs, and commit the results files.
- Checkpoint signatures are not verified yet (phase 15), so partial tiles are fetched only for tests; `tail` uses full tiles.
- TileClient has no retries or backoff yet (phase 16a).
- `version` prints `dev` when run from classes (`:app:run`); the jar manifest carries 0.1.0.
- bench has no sources or JMH plugin yet (phase 8).
- web/ pins TypeScript 6.0.3 (typescript-eslint does not support 7.x yet); see DECISIONS.md.
- `docker compose up --build` is slow on a cold cache (image pulls plus Gradle build, several minutes).
- Planned/actual hours for day 1 were not available to the agent; owner to fill in. Phase 1 has no gate row yet, because the agent does not know its plan day; owner to add.
