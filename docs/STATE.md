# State

Current phase: 2 done. Next: phase 3.

## Phases done
- 0a: Gradle 9.9.4 wrapper, version catalog, modules core/ct/app/bench, Error Prone + NullAway + Spotless, test tasks (`test`/`stressTest`/`fuzzTest`), CLI `firstcert version|selfcheck`, `Config.fromEnv`, JSON logback, CI with secret scan (R59, R83).
- 0b: Dockerfile (3 stages, non-root), docker-compose (postgres 17 + selfcheck), Makefile, `scripts/ui_check.sh`, lean React app in `web/`, CI ui-check step, preregistration.md, Apache-2.0 LICENSE, frontend rules in agent files (R67, R73, R74, R75).
- 1: module ct (package firstcert.ct): `LogList` (Chrome v3 `tiled_logs`, candidates by date), `Checkpoint` (signed-note parse, no verification), `TileClient` (checkpoint + data tiles, tlog-tiles index paths, gzip, 2 MiB cap, 404/429/5xx/timeout exceptions, no retries, no redirects), `LeafDecoder` (TileLeaf framing, RFC 6962 leaf hash, 64 KiB entry cap, `Rejected` records), `Dedupe.dedupeKey` (SHA-256 of issuer DN DER + serial). Fixtures from Let's Encrypt Sycamore2027h1 (5 full + 1 partial data tile, level-0 hash tiles, checkpoint). `data/ct/log_list.json` committed. CLI: `logs candidates`, `logs growth`, `tail --once`. Logs chosen: sycamore2027h1 and parcelyard2027h1 (60-minute growth run 20261223T000735Z-beaac4, committed); rule and spec notes in docs/logs.md (R1, R10, R32, R51).
- 2: `firstcert.ct.CertNames.extract` (SAN dNSNames, CN only without SAN, 1,000-name cap, BouncyCastle) and `firstcert.core.normalize` (`Normalizer`, `NormalizedName`, `RejectReason`): UTS #46 for IDN labels, confusable skeleton on non-ASCII characters only, Guava registrable domain. CLI: `names` (R2, R3, R10).

## Commands
- `make build` / `make test` / `make fuzz-short` (jqwik 10000 tries) / `make stress`
- `make ui-check`: `web/` npm ci, typecheck, lint, test, build (also runs in CI)
- `make web-dev`: Vite dev server; proxies /api, /healthz, /readyz to localhost:8080
- `make up` / `make down` / `make logs`: Docker Compose (copy `.env.example` to `.env` first; `.env` is gitignored)
- `./gradlew :app:run --args="logs candidates --at 2027-03-19"`: tiled logs usable at a date
- `./gradlew :app:run --args="tail --once --log sycamore2027h1"`: newest full tile, one line per entry (index, timestamp, type)
- `./gradlew :app:run --args="names --tile ct/src/test/resources/tiles/sycamore2027h1/tile/data/x007/x600/365 --first-index 1945693440"`: one line per certificate name (index, ascii, registrable, or index, REJECTED, reason)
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
- Checkpoint signatures are not verified yet (phase 15), so partial tiles are fetched only for tests; `tail` uses full tiles.
- TileClient has no retries or backoff yet (phase 16a).
- `version` prints `dev` when run from classes (`:app:run`); the jar manifest carries 0.1.0.
- bench has no sources or JMH plugin yet (phase 8).
- web/ pins TypeScript 6.0.3 (typescript-eslint does not support 7.x yet); see DECISIONS.md.
- `docker compose up --build` is slow on a cold cache (image pulls plus Gradle build, several minutes).
- IP-address certificates have no DNS name; `names` prints `NO_NAMES` for them.
- The skeleton turns accented letters into letter + `?` (é -> e?), so later matching has to cover them by another route than skeleton equality.
- NormalizerProperties reads fixtures/slice (if it appears) as one name per line.
- 2026-12-23: the Docker build timed out fetching the Gradle distribution because one address of release-assets.githubusercontent.com (185.199.109.133) was unreachable from the dev machine. `make up` passed with a temporary compose override pinning another address; the repo is unchanged.
- Phase 2 has no gate row yet; owner to add.
- Planned/actual hours for day 1 were not available to the agent; owner to fill in. Phase 1 has no gate row yet, because the agent does not know its plan day; owner to add.
