# State

Current phase: 0b done. Next: phase 1.

## Phases done
- 0a: Gradle 9.9.4 wrapper, version catalog, modules core/ct/app/bench, Error Prone + NullAway + Spotless, test tasks (`test`/`stressTest`/`fuzzTest`), CLI `firstcert version|selfcheck`, `Config.fromEnv`, JSON logback, CI with secret scan (R59, R83).
- 0b: Dockerfile (3 stages, non-root), docker-compose (postgres 17 + selfcheck), Makefile, `scripts/ui_check.sh`, lean React app in `web/`, CI ui-check step, preregistration.md, Apache-2.0 LICENSE, frontend rules in agent files (R67, R73, R74, R75).

## Commands
- `make build` / `make test` / `make fuzz-short` (jqwik 10000 tries) / `make stress`
- `make ui-check`: `web/` npm ci, typecheck, lint, test, build (also runs in CI)
- `make web-dev`: Vite dev server; proxies /api, /healthz, /readyz to localhost:8080
- `make up` / `make down` / `make logs`: Docker Compose (copy `.env.example` to `.env` first; `.env` is gitignored)
- `fixtures bench results demo aws-up aws-pause aws-down aws-check aws-secrets`: placeholders, print "added in a later phase"

## Gates
| day | date | planned h | actual h | gate | status |
|-----|------|-----------|----------|------|--------|
| 1 | 2026-12-21 | not recorded | not recorded | 0b: build, fuzz-short, stress, ui-check, up/down, CI green | local checks pass; CI result recorded in the 0b commit follow-up |

## AWS sessions
| date | start | end | instances | checklist result |
|------|-------|-----|-----------|------------------|

## Open issues
- `version` prints `dev` when run from classes (`:app:run`); the jar manifest carries 0.1.0.
- bench has no sources or JMH plugin yet (phase 8).
- web/ pins TypeScript 6.0.3 (typescript-eslint does not support 7.x yet); see DECISIONS.md.
- `docker compose up --build` is slow on a cold cache (image pulls plus Gradle build, several minutes).
- Planned/actual hours for day 1 were not available to the agent; owner to fill in.
