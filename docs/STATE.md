# State

Current phase: 11, in progress. Done: rules of tuning and evaluation, dev slice download, `tune`, `EvalGuard`, `make freeze` (for the owner), V4 leases, CERT Polska feed, watchlist-v1 as default. The tuning run is done; the freeze waits for the owner.

## Phases done
- 0a: Gradle 9.9.4 wrapper, version catalog, modules core/ct/app/bench, Error Prone + NullAway + Spotless, test tasks (`test`/`stressTest`/`fuzzTest`), CLI `firstcert version|selfcheck`, `Config.fromEnv`, JSON logback, CI with secret scan (R59, R83).
- 0b: Dockerfile (3 stages, non-root), docker-compose (postgres 17 + selfcheck), Makefile, `scripts/ui_check.sh`, lean React app in `web/`, CI ui-check step, preregistration.md, Apache-2.0 LICENSE, frontend rules in agent files (R67, R73, R74, R75).
- 1: module ct (package firstcert.ct): `LogList` (Chrome v3 `tiled_logs`, candidates by date), `Checkpoint` (signed-note parse, no verification), `TileClient` (checkpoint + data tiles, tlog-tiles index paths, gzip, 2 MiB cap, 404/429/5xx/timeout exceptions, no retries, no redirects), `LeafDecoder` (TileLeaf framing, RFC 6962 leaf hash, 64 KiB entry cap, `Rejected` records), `Dedupe.dedupeKey` (SHA-256 of issuer DN DER + serial). Fixtures from Let's Encrypt Sycamore2027h1 (5 full + 1 partial data tile, level-0 hash tiles, checkpoint). `data/ct/log_list.json` committed. CLI: `logs candidates`, `logs growth`, `tail --once`. Logs chosen: sycamore2027h1 and parcelyard2027h1 (60-minute growth run 20261223T000735Z-beaac4, committed); rule and spec notes in docs/logs.md (R1, R10, R32, R51).
- 2: `firstcert.ct.CertNames.extract` (SAN dNSNames, CN only without SAN, 1,000-name cap, BouncyCastle) and `firstcert.core.normalize` (`Normalizer`, `NormalizedName`, `RejectReason`): UTS #46 for IDN labels, confusable skeleton on non-ASCII characters only (accents and strokes dropped), Guava registrable domain. CLI: `names` (R2, R3, R10).
- 3: `scripts/fetch_tranco.sh`; Tranco list 382KL (2026-12-09) in `data/tranco/`; `firstcert.core.watchlist` (`Brand`, `Watchlist`, `WatchlistBuilder`, `TrancoList`, stopwords); `data/watchlist/watchlist-v0.json` (10,000 brands); `firstcert.core.match` (`ContainmentIndex`: rolling hash + open addressing + byte check; `BrandIndex`: Tranco exclusion, skeleton labels, probe cap; `TrancoFilter`: list fingerprints with a secret random key per build; `IndexFile`: FCIX v2). Property tests against a String.indexOf oracle. CLI: `watchlist build`, `index build`, `match`. Local one-off numbers, not results: an index build takes about 1.2 s, nearly all of it fingerprinting the 1M listed domains (the 10,000-brand table alone took about 14 ms), 16 MiB heap after the build (R4, R5, R8, R10).
- 4: `firstcert.core.oracle.BruteForceOracle` (String.indexOf reference, EXACT only; TYPO and APPROX throw UnsupportedOperationException) and `BrandIndexOracleProperties` (I1, I2); ct `TileSource` with `HttpTileSource` and `FileTileSource`; `firstcert.app.pipeline` (`Pipeline`, `TileFetcher`, `EntryProcessor`, `AlertSink`, `StdoutSink`, `AlertCandidate`, `RunStats`, `PipelineException`): virtual fetch threads with a per-log limit, queue of 64 tiles, fixed worker pool, first failure stops the run in under 5 s. Every fetched tile accounts for exactly `width` entries (`TileEntryCountException` otherwise) and `RunStats.entries + rejected` is the number requested. CLI: `replay`. The five fixture tiles give 1,280 entries, 0 rejected, 167 alerts with watchlist-v0, equal to the oracle (R11, R14, R53, R55).
- 5a: Flyway migrations `V1__coordination.sql` and `V2__alerts.sql`; `firstcert.app.db` (`Db` pool with `transaction`, `JobStore` for logs, watchlists, jobs and local work units, `WorkUnit`, `FencedCommitException`); `firstcert.app.pipeline`: `JdbcAlertSink` (progress, alerts and rejected entries in one transaction, conditioned on lease epoch and previous `done_upto`; every 4 tiles), `TileSequencer` (index order, window of 128 tiles), `UnitRunner`, `LiveTail`. CLI: `replay --sink jdbc`, `tail --follow`. Integration tests against PostgreSQL 17 in Testcontainers: `JdbcSinkIT`, `LiveTailIT` (R11, R15, R19).

- 5b: `firstcert.app.api` (`ApiServer`, `HealthHandler`, `AlertsHandler`, `StaticFiles`): `/healthz`, `/readyz`, `GET /api/alerts`, the built web app; `AlertQueries`; CLI `api`, `replay --reuse`; `FC_WEB_DIR`. web/: typed API client and `/alerts` page, `/` redirects there. Compose services postgres, replay-fixtures, api (selfcheck removed). Image for amd64 and arm64, pushed by CI on main to ghcr.io/nirmalraj142007-byte/firstcert. Integration test `ApiServerIT` (R56, R59, R69, R70, R71).
- 6: AWS deployment: `infra/firstcert.yaml` and `scripts/aws-{secrets,up,pause,down,check,run}.sh`. One `t4g.small` in the default VPC runs PostgreSQL 17 and the API in Docker, image pulled by digest at boot, secrets in SSM SecureStrings, port 22 closed, self-stop 180 minutes after a boot, stack policy against replacing the instance. Verified on 2026-12-25: first boot, a 30-minute tail, stop and start, and `aws-up` on a running box (R19, R57, R58, R60, R73).

- 7: `scripts/poll_feeds.py` + `.github/workflows/poller.yml` (cron 7,22,37,52): derived fields of phishunt go to the `data` branch; PhishStats (API), OpenPhish, PhishTank and Safe Browsing go to the private repository `firstcert-feeds`; docs/feeds.md. Baselines `firstcert.core.baseline.NaiveMatcher` (`matchExact`, `matchTypo`) and `AhoCorasickMatcher`, equal to the oracle in `BaselineOracleProperties` (generators now in `MatchCases`). Local checks on 2026-12-25 passed: build (10000 jqwik tries), fuzz-short, stress, ui-check, make up/down, poller dry run. First GitHub runs the same day: four feeds answered, the public branch held only phishunt rows, cron.csv and counts, no host or key was in the Actions log, and a second run added no rows (R21, R22, R28, R29).

- 8: Gradle project `:phishing-catcher` in `baselines/phishing-catcher/` (GPL-3.0-only): `PhishingCatcherScorer`, `PinnedTld`, `rules.json`, `suffixes.dat`; `PcDiffTest` equals the original on 1,000 domains and 60 edge cases, written by `scripts/pc_diff.py`. bench: `ContainmentBench` (custom, ahocorasick, naive at 1,000, 10,000 and 200,000 brands; 1,000 fixture names, seed 42; every fork first requires equal matches). `scripts/bench_quick.py`, `scripts/regen.py`, CI step `make results-check`. README.md and docs/licences.md. Local checks on 2026-12-25 passed: build (10000 jqwik tries), fuzz-short, stress, ui-check, make up/down (R23, R40, R54, R68).

- 9: typo matching. `firstcert.core.match`: `BandedDamerauLevenshtein` (optimal string alignment, banded), `DeleteKeyIndex` (symmetric deletes, SipHash-2-4 with its own random key, open addressing at load 0.5, brand ids in the slots, postings only for shared keys), `ProbeBudget`; `BrandIndex.match` gives EXACT and TYPO, `matchExact` only EXACT, `stats()` the sizes; `IndexFile` is FCIX v4. `BruteForceOracle` has TYPO, `NaiveMatcher.matchTypo` follows the same rules. Property tests: `BandedDlProperties`, `DeleteKeyIndexProperties`, `BaselineOracleProperties`. The five fixture tiles now give 228 certificate-brand pairs, 151 of them EXACT. JMH: `TypoBench` (R6, R53).

- 10: approximate containment, tiers, scores. `DeleteKeyIndex.findApprox` (brands of 6 to 24 characters one edit from a part of a label; windows after a hyphen or digit first; probes remembered per label), `BrandIndex.match` gives EXACT, TYPO and APPROX, `matchExactAndTypo` the first two, `probeOverflows()`; `SipHash24`. The oracle has APPROX (`ApproxContainmentProperties`, `ApproxContainmentTest`). `data/watchlist/watchlist-v1.json`: 200,000 brands, tiers 100 / 900 / 9,000 / 190,000. `firstcert.core.score` (`Scorer`, `ScorerConfig`), `config/scorer-v1.json`, `config/keywords.txt`; `alerts.score` is stored, alerts below 0.10 are not; migration `V3__scores.sql` (`jobs.scorer_sha`); `replay --reuse` compares watchlist and scorer hashes. `IndexFile` (still FCIX v4) and `Watchlist` are read and written in pieces (R4, R7, R27, R85).

## Commands
- `make build` / `make test` / `make fuzz-short` (jqwik 10000 tries) / `make stress`
- `python3 scripts/poll_feeds.py --dry-run`: all feeds into `build/poll-dry-run/{public,private}`; keys from `PHISHSTATS_KEY`, `SAFEBROWSING_KEY`
- `make script-tests`: tests of the poller and of results-check (also in CI)
- `make ui-check`: `web/` npm ci, typecheck, lint, test, build (also runs in CI)
- `make web-dev`: Vite dev server; proxies /api, /healthz, /readyz to localhost:8080
- `make up` / `make down` / `make logs`: Docker Compose; `make up` builds, waits for postgres, replays the fixtures in the foreground (once per database), then starts the api on http://localhost:8080 and waits until it is healthy (copy `.env.example` to `.env` first; `.env` is gitignored)
- `./gradlew :app:run --args="api"`: the API and `web/dist` on `FC_HTTP_PORT`; needs PostgreSQL and `FC_DB_PASSWORD`; reads or builds the index in `FC_INDEX_DIR`
- `curl 'localhost:8080/api/alerts?day=2026-12-21&limit=3'`: the fixture alerts (limit 1 to 200, default 50)
- `./gradlew :app:run --args="logs candidates --at 2027-03-19"`: tiled logs usable at a date
- `./gradlew :app:run --args="tail --once --log sycamore2027h1"`: newest full tile, one line per entry (index, timestamp, type)
- `./gradlew :app:run --args="names --tile ct/src/test/resources/tiles/sycamore2027h1/tile/data/x007/x600/365 --first-index 1945693440"`: one line per certificate name (index, ascii, registrable, or index, REJECTED, reason)
- `./gradlew -q :app:run --args="logs range --log sycamore2027h1 --from 2026-12-10T00:00:00Z --to 2026-12-10T06:00:00Z"`: entry and tile range of a time range (about a minute)
- `slice measure --log sycamore2027h1,parcelyard2027h1 --from <ISO> --to <ISO> --tiles 20`: what the download of a range would cost, from a few tiles; `slice fetch` with the same options downloads it into `build/tuning/slice` (not in git), and run again it goes on where it stopped; never more than 8 requests at a time per log, and all wait after a 429 or an error. Sample of 2026-12-28 for the dev slice, 10 tiles per log: 7.5 + 2.8 GB to download, 0.6 GB on disk, about 2.5 to 3.7 hours
- `./gradlew :app:run --args="logs growth --minutes 60"`: checkpoint of every candidate each 60 s; writes `results/raw/log_growth/<run_id>.csv` and `<run_id>.summary.json`
- `scripts/fetch_tranco.sh 2026-12-09`: downloads that day's Tranco list to `data/tranco/<ID>.csv.gz`, prints ID and SHA-256
- `./gradlew :app:run --args="watchlist build"`: rebuilds `data/watchlist/watchlist-v1.json` (200,000 brands of the Tranco list 382KL; options `--tranco-id`, `--limit`, `--out`; `--limit 10000 --out data/watchlist/watchlist-v0.json` rebuilds the small one); the log has build time and tier counts
- `./gradlew :app:run --args="index build --watchlist data/watchlist/watchlist-v0.json --out <dir>"`: writes `<dir>/watchlist-v0.fcix` and prints the number of delete-keys, the table's capacity and load factor, and the index size by part; needs `data/tranco/<ID>.csv.gz` of that watchlist. The file is private (it holds the hash base and the fingerprint key): never commit, log or serve it
- `./gradlew -q :app:run --args="match login-paypal-secure.com"`: brands in a name (type, brand, label, span, edit distance, score, median lookup time); `--index <file.fcix>` uses an index file, otherwise the index is built in memory
- `./gradlew -q :app:run --args="replay --source fixtures --sink stdout"`: runs the pipeline over the saved tiles; one JSON alert per line on stdout, totals in the log on stderr. For the real log: `--source http --log <name> --from-tile <a> --to-tile <b>` (b exclusive). Every match is printed with its score. Options `--threads`, `--index <file.fcix>`, `--watchlist <json>`, `--scorer <json>` (default `config/scorer-v1.json`)
- `--sink jdbc` on the same command stores the range as a new 'replay' job and prints the job id. It needs `make up` and `FC_DB_PASSWORD` in the environment; the schema is migrated first
- `./gradlew -q :app:run --args="tail --follow --minutes 2 --sink jdbc"`: follows a log (default sycamore2027h1, `--log <name>`) as a new 'live' job; prints job, units, entries, tree size at start and end, last saved entry, `lag` (entries in full tiles not saved, against a checkpoint read at the end) and `max_lag`; every poll logs its lag. Same database settings
- `docker compose exec postgres psql -U firstcert -c "SELECT count(*) FROM alerts"`: look into the database
- CLI logs (JSON) go to stderr; command output goes to stdout
- `python3 scripts/pc_diff.py`: regenerates `baselines/phishing-catcher/` (tables and expected scores) from the pinned original; needs git and uv
- `make bench-quick`: 10 to 15 minutes; needs a clean commit and an idle machine (Windows host included), otherwise it stops; writes `results/raw/jmh/<run_id>.json` and `.env.json`. `python3 scripts/bench_quick.py --allow-load` records the load instead of stopping
- `./gradlew :bench:jmhJar`, then in `bench/`: `java -Xms2g -Xmx2g -jar build/libs/bench-0.1.0-jmh.jar TypoBench -p brands=200000 -f 2` (options as in JMH): time per name of exact, exact + typo and exact + typo + approx, for all names and for those not on the Tranco list
- `make results` / `make results-check`: `results/jmh_summary.csv` and `results/charts/scaling.svg` from the raw outputs / fails if the committed ones are missing or differ, passes with "no results yet" without raw files (also in CI)
- `JAVA_OPTS=-Xmx5g app/build/install/firstcert/bin/firstcert tune`: applies the tuning rules to `build/tuning/slice`, prints the numbers, writes `results/raw/tuning/<run_id>.json`, `build/tuning/top200.csv` and `top200_domains.csv`; `--write-config` also writes `config/`
- `make freeze`: owner only, once: tags `frozen-v1` and pushes the tag. Keep `build/index/watchlist-v1.fcix` afterwards
- Index file for the evaluation: `build/index/watchlist-v1.fcix`, SHA-256 `147b177faa1707d2ae9d19b4c51d5fcfc5dfca613ee9336341f7c194f7fff289`, built on 2026-12-28. It holds secret keys: git-ignored (`*.fcix`, `build/`), never to be published, copied to a bucket or put into an image. If it is lost, a rebuild has another hash but must give identical matches (`RebuiltIndexTest`); then note the new hash here and say so in the evaluation.
- `fixtures bench demo`: placeholders, print "added in a later phase"
- AWS (profile `firstcert`, us-east-1; `aws login --profile firstcert` when expired): `make aws-secrets` (once), `make aws-up` (create, update or start; `AUTO_SHUTDOWN_MINUTES` overrides 180), `make aws-pause` (stop; the database stays), `make aws-down` (delete the stack and the database; bucket and secrets stay), `make aws-check` (appends to "AWS sessions")
- `scripts/aws-run.sh "tail --follow --minutes 30 --sink jdbc"`: one firstcert command on the control box; prints its output and the end of its log
- `.venv/bin/cfn-lint infra/firstcert.yaml` (after `python3 -m venv .venv && .venv/bin/pip install cfn-lint`)

## Gates
| day | date | planned h | actual h | gate | status |
|-----|------|-----------|----------|------|--------|
| 1 | 2026-12-19 / 2026-12-21 | 2.5 | ~3.0 (est.) | 0a + 0b: build, CI, React shell, make up, pre-registration | pass |
| 2-3 | 2026-12-21 / 2026-12-23 | 2.5 | ~1.5 (est.) | 1: static-ct-api client, tile decoder, log selection | pass |
| 3-4 | 2026-12-23 | 2.5 | ~1.5 (est.) | 2: certificate names, normalization, skeleton | pass |
| 4-5 | 2026-12-23 | 3.0 | ~1.5 (est.) | 3: Tranco watchlist, containment index, index file, match CLI | pass |
| 5 | 2026-12-23 | 2.0 | ~0.5 (est.) | 4: brute-force oracle, tile sources, bounded pipeline, replay CLI | pass |
| 6 | 2026-12-24 | 1.0 | ~0.6 | 5a: PostgreSQL schema, fenced transactional sink, live tail | pass |
| 6 | 2026-12-24 | - | ~0.4 (est.) | 5b: alerts API, alerts page, compose stack, multi-arch image | pass |
| 8 | 2026-12-25 | 2.0 | ~1.5 (est.) | 6: end-to-end on AWS | pass |
| 8 | 2026-12-25 | 2.0 | ~0.6 (est.) | 7: feed poller, baseline matchers | pass |
| 8 | 2026-12-25 / 2026-12-26 | 2.0 | ~1.3 (est.) | 8 (gate 2): phishing_catcher port, benchmark, results pipeline | pass |
| 9 | 2026-12-27 / 2026-12-28 | 2.0 | ~0.8 (est.) | 9: typo matching with symmetric deletes | pass |
| 10 | 2026-12-28 | 2.0 | ~0.4 (est.) | 10: approximate containment, tiers, scoring | pass |

Day 8 gate run (one-off numbers, not results): `/healthz` and `/readyz` 200; 30-minute tail of sycamore2027h1: 119 units, 385,792 entries, lag 0 at the end (largest 4,608), 39,883 alerts stored, 0 rejected entries, no container restart or OOM kill; the alerts were still there after a stop and start; `aws-check` PASS.

## AWS sessions
| date | start | end | instances | checklist result |
|------|-------|-----|-----------|------------------|
| 2026-12-25 | 14:36 UTC | 15:10 UTC | t4g.small (stopped) | PASS |
| 2026-12-25 | 15:12 UTC | 15:14 UTC | t4g.small (stopped) | PASS |

## Open issues
- **Before the freeze, for the owner: two things in the tuning result (run 20261228T114347Z-31281f) look wrong.** The rules were applied as written and nothing was changed.
  1. Rule 1 made 17,567 of 200,000 brands stopwords (43% of those with 6 characters), which removes their EXACT matches too. Among them: kraken, ledger, trezor, opensea, chase, revolut, nubank, bet365, 1password, inpost. The rule counts all types before any floor: 13,022 of them are over 2,000 a day only because of APPROX, and 8,965 have fewer than 100 EXACT alerts a day.
  2. The score leaves little room below the top brands. At the floor of 0.70 only brands up to rank 9,991 can still give an alert (7,485, of them 6,555 not stopwords), those below rank 709 only with a keyword and at least two hyphens. The place 500 of a day needs a score of about 1.20 to 1.35, which only the brands up to rank 12 can reach (google, cloudflare, amazonaws, facebook, ezviz7, fbcdn, gstatic, microsoft, youtube, apple); paypal reaches 0.89 at most. So K = 500 would hold almost only names like facebook-...: 192 of the 200 best domains are `facebook...ph`. This comes from the rank weight 1 / log10(rank + 9), which no tuning rule touches.
- The feed collector's scheduled runs all succeed, but GitHub starts only about 5 a day instead of 96: from 2026-12-25 21:07 to 2026-12-27 23:52 11 scheduled runs, 213 missed slots, gaps of up to 7 hours. Owner decision of 2026-12-28: leave it. PhishStats, phishunt and PhishTank carry their own listing times, so rare polls do not make those less exact; an entry of phishunt or PhishTank that comes and goes between two polls is missed. Only OpenPhish has no times (docs/feeds.md).
- The evaluation rules are docs/eval_rules.md: OpenPhish worst case, ranking by distinct registrable domain, CERT Polska as its own group.
- The evaluation migration of phase 22 is V5: V3 holds the scores and V4 the leases.
- The phase that makes the top-500 phished-brand list needs PhishStats titles from 14 to 31 December 2026, which the poller does not store: ask the API with `_where=(date,gt,...)` and the key.
- Add the secret `SAFEBROWSING_KEY` before 2027-01-01; until then Safe Browsing is skipped. Check that the first run after that says `key_ok` (or `ok`).
- Recount new registrable domains on 2026-12-31 from live polls: the evaluation needs at least 300 in 1-15 January. The backfill of 25 December suggests about 30 a day (about 450), before any filter of the evaluation-set rule.
- The workflow's `actions/checkout@v4` and `actions/setup-python@v5` target Node 20, which GitHub has deprecated (ci.yml uses `checkout@v4` too).
- A Safe Browsing check asks about a host's root URL only (full URLs are not stored).
- GitHub switches schedules off after 60 days without repository activity.
- Phases 16a and 22-25a must read both places, the public `data` branch and the private repository `firstcert-feeds`, and publish only totals for restricted sources (OpenPhish, PhishStats, PhishTank, Safe Browsing).
- The stopped control instance's 20 GB disk costs about $1.60 a month until `make aws-down`.
- EXACT matching alone, without scores, gave 39,883 alerts from 385,792 entries in 30 minutes on the live log. The precision of any alert is not measured yet.
- Do not run `make aws-up` before phase 19b: the image CI pushes now uses watchlist-v1, and the box's 512 MB api container cannot build its index.
- Phase 19b: boot script changes don't reach an existing control box; must be solved without losing the database. The script is part of UserData, which cloud-init runs once, so today only `make aws-down` and `make aws-up` change it, and that loses the database.
- The image the box runs is what CI last pushed to `:main`, which need not be the local checkout.
- `FC_ADMIN_TOKEN` is set on the box; no code reads it yet.
- Checkpoint signatures are not verified yet (phase 15), so partial tiles are fetched only for tests; `tail` uses full tiles.
- TileClient has no retries or backoff yet (phase 16a).
- `version` prints `dev` when run from classes (`:app:run`); the jar manifest carries 0.1.0.
- Benchmark run 20261226T171340Z-7aad84 (local, `results/jmh_summary.csv`): for exact matching the Aho-Corasick library is faster than `BrandIndex` at every size (682 against 1,277 ns per name at 200,000 brands). Naive search does 318 names/s at 200,000 brands, more than the predicted 200 at most.
- Pre-registered but not measured as a result yet: the index with the typo path, the approximate path, and index memory at 200,000 brands. The run above covers exact matching only; the numbers below are local one-offs.
- Typo path, local one-off numbers (2026-12-28, not results): exact + typo at 200,000 brands on one thread takes 14.3 +/- 1.0 us per name over the benchmark's 1,000 names, about 70,000 names/s against the predicted 50,000 at least. Without the 268 names that end at the Tranco check it is 21.4 +/- 3.3 us, about 47,000 names/s (JMH, 2 forks of 10 iterations). In the same session the larger table of 2026-12-27 took 15.1 +/- 1.4 us over all names.
- Index memory at 200,000 brands: 157 MB in arrays, predicted at most 200 (355 MB before the table was shrunk, see DECISIONS.md): delete-key table 140.1, postings 1.1, containment 7.7, Tranco fingerprints 8.0. 8,754,831 delete-keys, 80,130 of them shared, capacity 17,509,662, load 0.500. Live heap after `index build`: 176 MiB. A build takes about 3.0 to 4.2 s (target: at most 5). watchlist-v0 (10,000 brands): 13.7 MB.
- Approximate path, local one-off numbers (2026-12-28, not results), 200,000 brands, one thread, all 1,714 distinct fixture names: the whole match takes 7.9 us in the median (mean 31, 99th percentile 277); for the 1,251 names not on the Tranco list 20.9 us (mean 43, 99th percentile 287). Without APPROX: 3.4 and 9.6 us. Predicted: at most 40 us in the median. 30 names (1.8%, or 2.4% of the unlisted ones) reach the probe cap; against 10,000 brands the oracle finds 16 more matches in those 30. No name gave a match that the oracle does not have.
- Alert volume, one-off numbers from the 1,280 entries of the fixture tiles: with watchlist-v1 2,971 stored alerts per 1,000 entries (EXACT 789, TYPO 628, APPROX 1,554); the floor of 0.10 removed 3,552 of 7,355, all but 76 of them APPROX. With a score of at least 0.3 it is 283, at least 0.5 36. The alerts are of 672 registrable domains. With watchlist-v0 505 (EXACT 118, TYPO 60, APPROX 327), and the floor removes nothing. One name gives many alerts when brands resemble each other (instagram, instagramm, instgram, ...): the 30 best alerts are of 15 names.
- Memory of the 200,000-brand index: smallest heaps that worked (serial GC, 2026-12-28) are 231 MiB to read it (460 before the file was read in pieces; 185 with `-XX:MaxNewSize=16m`, since the serial collector keeps a third of the heap for new objects) and 368 MiB to build and write it (564 before). The image holds both watchlists, and Compose gives its containers 1 GB. Still to do in phase 19b: the control box builds its index in a one-off run with a heap of about 384 MiB, which leaves almost nothing for the work itself. Either raise that limit within the 2 GB of a t4g.small or ship a built index.
- Known limits of TYPO: only the registrable label is searched, only tokens of 5 to 26 characters, so a 4-letter typo of a 5-letter brand is not found.
- The edit distance is not stored in `alerts`; the score includes it.
- `replay --reuse` (and so `make up`) compares range, watchlist and scorer (configuration and `Scorer.RULES_VERSION`, which must be raised when the scoring code changes), not the version of the matching code: after a change of that code alone the old job is shown until its volume is removed.
- When app starts to use `:phishing-catcher`, the Docker image becomes GPL-3.0 as a whole; docs/licences.md lists what that change must do.
- Phase 19a and the evaluator: the original adds 10 points for Let's Encrypt certificates outside the scoring function; our comparison must do the same. Names must also be lowercased first, as its callback does.
- 268 of the benchmark's 1,000 names belong to listed domains and end at the Tranco check, for every engine alike.
- web/ pins TypeScript 6.0.3 (typescript-eslint does not support 7.x yet); see DECISIONS.md.
- `docker compose up --build` is slow on a cold cache (image pulls plus Gradle build, several minutes).
- IP-address certificates have no DNS name; `names` prints `NO_NAMES` for them.
- A first Docker build (empty Gradle cache mount) downloads Gradle from GitHub; on 2026-12-23 one address of that host was unreachable from the dev machine and such a download can time out. Retry.
- NormalizerProperties reads fixtures/slice (if it appears) as one name per line.
- Building an index (or `match` without `--index`) needs `data/tranco/<ID>.csv.gz`; reading a .fcix file does not.
- Known limits of APPROX: one edit only, brands of 6 to 24 characters, and long names may reach the probe cap; subdomain padding can use it up, which hides APPROX matches but no EXACT or TYPO ones in the registrable label.
- `BrandIndex.probeOverflows()` is not exported as a metric yet.
- Known limit, accepted: an ordinary word is only the exact matched text, so `mycloud`, which matches icloud as `ycloud`, still gives alerts when `cloud` is an ordinary word.
- Containment is noisy: the fixture alerts include ordinary words that are brands (`origin`, `capital`, `coral`). A keyword counts as a word of its own or directly next to the match; next to the match it may be the start of another word (`auth` in `paypalauthor`; in the fixtures `account` in `harveyaccounting.com`, now 16th of the registrable domains).
- `Pipeline` handles full tiles only.
- `alerts.score` and `jobs.scorer_sha` are NULL in jobs from before phase 10; `watchlists.rules` and `jobs.instance_types` are always NULL, and nothing writes `checkpoints` yet (they are not verified before phase 15).
- A work unit left behind by a failed local run stays 'leased' with its progress; no command continues it yet. A database outage ends a tail (only log outages are retried).
- `./gradlew build` needs Docker (Testcontainers) since phase 5.
- The `/alerts` page has unit tests (stubbed fetch) but was not looked at in a real browser in phase 5b.
- `/api/alerts` shows one job per day: a later, shorter job with alerts of a day hides a longer one.
- The API has no authentication; Compose publishes it on 127.0.0.1 only. The api container has no restart policy and needs the database when it starts.
- Actual hours for phases 1 to 3 are not known to the agent; owner to fill in the gate table.
