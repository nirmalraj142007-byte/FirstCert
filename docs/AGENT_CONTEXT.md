# FirstCert agent context

FirstCert detects lookalike phishing domains in public Certificate Transparency
(static-ct-api) logs, with leased, epoch-fenced multi-node replay on PostgreSQL.

## Stack (fixed; never add or swap)

JDK `HttpServer` and `HttpClient`; PostgreSQL 17 via pgjdbc, HikariCP, Flyway;
BouncyCastle, ICU4J, Guava; Jackson; SLF4J + Logback + logstash-logback-encoder;
Micrometer Prometheus; JUnit Jupiter, jqwik, Testcontainers; JMH, JOL, JFR;
lean React frontend in `web/` (React, React Router, Tailwind CSS, Vite, ESLint,
Vitest, Testing Library; Node 22; builds into `web/dist`; no state manager, no
UI kit, no chart library); Docker Compose; AWS CloudFormation on EC2; GitHub
Actions; Python 3.12 only for `scripts/` (poller, charts). No Spring, no Lombok.

## Pinned versions (`gradle/libs.versions.toml`, the single source)

Java 25 (toolchain), Gradle 9.9.4 (wrapper), JUnit Jupiter 5.13.4 / platform
1.13.4, jqwik 1.9.3, Testcontainers 2.0.5 (`testcontainers-postgresql`),
BouncyCastle 1.87, ICU4J 79.1, Guava 33.8.0-jre, Jackson 2.23.1, SLF4J 2.0.20,
Logback 1.5.38, logstash-logback-encoder 9.0, Micrometer 1.18.1, pgjdbc 42.7.15,
HikariCP 7.1.0, Flyway 11.20.3, hankcs aho-corasick 1.2.3, Jazzer 0.30.0,
JMH 1.37, JOL 0.17, Error Prone 2.48.0, NullAway 0.12.15, JSpecify 1.0.1,
google-java-format 2.0.0. Plugins: Spotless 8.12.0, Error Prone plugin 5.2.0,
JMH plugin 0.7.4.

Version substitutions (reasons also in DECISIONS.md):
- Error Prone 2.48.0, not newer: NullAway 0.12.x fails with Error Prone >= 2.49
  (`NoClassDefFoundError: DescendantOf`); 2.48.0 is the newest that works on JDK 25.
- google-java-format 2.0.0, not 1.37.0: 1.37.0 throws InvocationTargetException
  under Spotless on JDK 25; 2.0.0 works.
- JUnit 5.13.x, Logback 1.5.x, Flyway 11.x, NullAway 0.12.x are held to the
  series the plan names, although newer majors exist.

## Modules

- `core`: pure Java, no network. `ct`: CT log client (depends on core).
- `app`: pipeline, coordinator, API, evaluator, CLI `firstcert`
  (`firstcert.app.cli.Main`); depends on core and ct.
- `bench`: JMH (`bench/src/jmh`); depends on core and ct. `MatchBench`: paths exact, typo, approx (each contains the one before)
  and full (a whole log entry, `EntryMatcher`, which follows app's `EntryProcessor` and `CertificateMatcher`: change both), three
  engines; a combination that does not exist or fit is skipped with a reason, never estimated. `JolReport`: memory.
- `phishing-catcher` (folder `baselines/phishing-catcher/`): port of phishing_catcher, GPL-3.0-only,
  uses no other module; only `app` uses it. Never copy from it into the Apache-2.0 modules. The image is GPL-3.0 as a whole; docs/licences.md.
Root package `firstcert` (no domain is claimed). All build logic is in the root
`build.gradle.kts`.

- `core/match`: `BrandIndex` = `ContainmentIndex` (EXACT, all labels) + `DeleteKeyIndex` (TYPO, tokens of
  5-26 characters of the registrable label; k = 1 below 10 brand characters, else 2; APPROX, brands of 6-24
  characters one edit from a part of any label). A brand inside a token is EXACT, never also a TYPO of it; one that
  is EXACT or TYPO in a label is never APPROX there. Oracle and index (and `NaiveMatcher`, without APPROX) implement
  these rules separately: change all of them.
- `core/score`: `NameScorer.load` gives `PieceScorer` (v3, the default, `config/scorer-v3.json` and `.weights`: adds up
  weights of hashed pieces, scores names without a brand too (alerts with `brand_id` -1); trained by `scripts/scorer_v3.py`),
  `WeightScorer` (v2, `config/scorer-v2.json`: a sum of weights of `MatchFeatures`, `scripts/train_scorer.py`) or `Scorer` (V1, `config/scorer-v1.json`,
  tuned); v2 and V1 are kept for comparison, none is edited by hand. The words are in `config/*.txt`. A match they ignore (a `MatchClass` suppressed for the brand,
  TYPO or APPROX of an ordinary word, APPROX of a too short brand, in v2 also service labels) scores 0. `NameWords` has
  the rules they share. Never change `PieceFeatures` once weights are committed. Tests use `ScorerConfig.withTuning` or their own files and never depend on tuned values.
- `app/eval`: `SliceFetcher`, `Tuner` (rules in DECISIONS.md, phase 11, with amendment 2), `Positives` and `VariantChoice`
  (only for the rank weight), `DomainRanking` (places and tie-break, for every detector), `EvalGuard`: everything that evaluates
  calls `EvalGuard.requireFrozen()` first. The rules of the evaluation are docs/eval_rules.md. Tuning never sees
  log entries from 2027-01-01 on. `SliceNames`, `Listings`, `FeatureFile`, `DomainScores`, `FloorRule` (CLI `dataset`) make
  the private files under `build/scorer-v2/` for training v2 and for `scripts/compare_detectors.py`, the one test of amendment 3.
  `ListingTable`, `SliceDomains`, `PieceFile` make those under `build/scorer-v3/` for `scripts/rehearse.py` (amendment 4);
  `StoredDomains` counts domains above the floor without a stored alert (none since V5).
- `app/detect/Detectors`: FirstCert (0), phishing_catcher (1), the same with the top-500 list (2), dnstwist (3); `Detectors.ALL` has the
  floors of amendment 6, `jobs.detectors` those of a job, which its workers take from there. FirstCert has a row per certificate, the others
  only the best of a domain and day in a work unit (`AlertCandidate.isPerCertificate`, `LeaseRepository.deleteWorse`): it must never depend on
  who committed what. `KeywordTable` raises points without touching the frozen port. `job floors` is the safety rule (2,000 domains a day).
  After a change run `scripts/compare_java_python.py`. Names of dnstwist: `scripts/gen_dnstwist.py`, never edited by hand.
- `app/detect/NullDetector`: the null baseline: a random order of the registrable domains of each day, from a hash with a fixed seed.
  `EvalCount` (CLI `eval count`): totals of the domains for the evaluation, never a domain itself.
- `app/coord`: `JobPlanner`, `LeaseRepository`, `Heartbeater`, `Lease`, `Worker`, `WatermarkTracker`, `UnitScope`. Only PostgreSQL's
  clock decides who may claim a unit; only the epoch decides who may commit, so a late commit counts if nobody has claimed the
  unit since. All writes of progress, alerts, rejected entries, `tile_roots` and `unit_audits` go through `LeaseRepository.commit`
  (only `Auditor` adds its verdict: `checkpoint_size`, `root_ok`); never write them
  elsewhere, never retry a fenced commit. `commit` itself repeats after a transient error (`DbErrors`, by SQL state) and
  recognises its own commit if the connection broke during COMMIT. Repeatable transactions use `Db.retrying`, others
  `Db.transaction`. Units of a tail have owner `local`, epoch 0 and no expiry.
- `Worker` runs a job, `FC_MAX_UNITS` (4) units at once; `worker` and `replay --sink jdbc` both use it. One `Pipeline` per process: fetches
  per log, 64 waiting tiles and matching threads are totals for all its units. `WatermarkTracker` alone decides what may be
  committed; `TileSequencer` holds the results until then. No unit has a deadline: `Heartbeater` gives one up when its lease is lost
  or after 2 minutes without a commit. At the end `processed + rejected = range_size` in `unit_audits`.
- `UnitScope` (`FC_SCOPE=structured|executor`) holds the threads of a run and of a worker. `StructuredUnitScope` is the only class
  that may use `StructuredTaskScope`. Only the thread that opened a scope may fork, join and close; another thread ends it by
  making a task fail. Closing waits for the tasks, so everything that runs in one must obey interrupts. Never write to the
  database from a virtual thread that may be interrupted: that closes the connection.
- `app/fixtures`: `LogCopier` saves tiles as the log sent them (`fixtures fetch`), `SavedLog` is their layout (`.gz` = came with
  Content-Encoding gzip), `FixtureServer` serves them and counts requests (`/stats`: asked for, served, refused). `FC_LOG_BASE_URL` makes `--source http` read
  from such a server. It is the only place for faults of a log (`Faults`: refusals, latency, outage) and for replaced files (`--replace`);
  they never touch `/stats` and `/healthz`. `DamagedTiles` (`fixtures corrupt`) breaks tiles and says what must be rejected, never by asking the decoder. `db/JobResults`: digest, audit and comparison of jobs (`digest`).
- `app/pipeline/LogAccess`: the only place that asks a log again (`RetryPolicy`, one `CircuitBreaker` per log, Retry-After,
  10 minutes of patience, meaning of 403). Everything that reads a log over HTTP goes through it; never add another retry
  around it. `TileClient` asks once. Waiting uses `Ticker`, `FakeTicker` in tests.
- `ct`: a checkpoint is used only as a `VerifiedCheckpoint`, which only `CheckpointVerifier` makes; a bad signature is never a
  warning. `MerkleVerifier` proves roots of data tiles with the log's hash tiles, read through `LogFiles` (client or `SavedLog`).
- `app/coord/Auditor` (`audit`): proves the stored root of every tile; a tile without a root, or a job from before V6, never passes.
  Each `TileResult` carries the root of the entries that were really processed, or null.
- `app/retrohunt/AddedBrands`: brands after the frozen watchlist, in a file outside `data/watchlist/`, append-only. A retro-hunt
  stores only alerts of these (`CertificateMatcher.ofAddedBrands`).
- `app/api`, alerts: `AlertQueries.ranking` is `DomainRanking` in SQL (a place per registrable domain and day): change both, `AlertsHandlerIT` compares
  them. Filters choose among the first k places and change none; a cursor holds job, score and hash. Answers about finished jobs stay in `Cached`,
  others 10 s. `RateLimiter` knows a client only by the address of its connection, never by a header; `/healthz` has no limit. `Responses.send`
  alone writes headers. `load/run.sh` runs k6 (pinned image) from an address on `FC_RATE_ALLOWLIST`.
- `app/api`: `ClusterMonitor` is the only thing that reads the database for `/api/cluster`, once a second for each job at most. Owners
  (host names) never leave the server, only `worker <n>`. Show nothing there that the database does not know. `/api/results/<name>` and
  `/charts/` serve the published files of `FC_RESULTS_DIR` (`results`, in the image without `raw`).
- `web/`: `src/api/types.ts` is the shape of every answer, also of results files that are not written yet. `usePolling` is the only loader
  (`'once'` for everything but `/cluster`). `unitStates.ts` is the only map from unit state to colour. No `style` attribute (CSP). No number
  without data; `?state=` shows demo states with a label. `UnitLegend` explains the squares of `UnitGrid` and counts the units of each state.
- `chaos/`: `reference_local.sh`, then `kill_local.sh`, `log_outage_local.sh`, `zombie_local.sh`, `dbpause_local.sh`, `logfaults_local.sh`, `malformed_local.sh` and
  `equal_resources_local.sh` (make targets `<name>-local`; `--trial <tiles>` keeps results out of `results/`, `--tiles <n>` is a shorter range that counts, with a reference of its own).
  They never delete a job or a volume and remove only containers they started; `lib.sh` has the shared part. A full run counts whatever it shows:
  one that ends early saves a failed result too (`ended_early`). Results files of failed tests are committed.
  Workers in Compose (profile `workers`) read one index file that the service `index` builds before they start.
- `baselines/top500/`: the phished-brand list for phishing_catcher, made by `scripts/build_top500.py`; lines with `#` are its
  header. `eval/tiers/<n>.txt` (`watchlist tiers`): brand ids by rank, each file a prefix of the next.
- `core/baseline`: `NaiveMatcher` and `AhoCorasickMatcher`, the comparison points; they search the
  same labels as `BrandIndex` and must equal the oracle (`BaselineOracleProperties`, cases in `MatchCases`).
- Poller: `scripts/poll_feeds.py` (stdlib only; tests `python3 -m unittest discover -s scripts`), run by
  `.github/workflows/poller.yml`. Only derived fields, never full URLs; hosts are never printed. Only
  phishunt rows go into this repository's `data` branch; restricted sources and Safe Browsing results go to
  the private repository `firstcert-feeds` and are published as totals only. docs/feeds.md.

## Tests

`StructuredTaskScope` is a preview API in Java 25, so `app` (and only `app`) is compiled and run with `--enable-preview`:
set in `build.gradle.kts` for compiling, tests and the start script, which `:app:run`, the Docker image, Compose and AWS use.
Anything that starts app in another way needs the flag too, also with `FC_SCOPE=executor`. bench does not use app.
CI runs the app tests with both values of `FC_SCOPE`.

Names: `*Test`, properties `*Properties`, integration `*IT`. Tags:
`@Tag("stress")` and `@Tag("fuzz")`. Tasks per module: `test` (excludes both
tags), `stressTest`, `fuzzTest`; `check` runs all three. jqwik tries:
`-PjqwikTries=N` (default 1000). Never mock the index, oracle, baselines or PostgreSQL.

## Conventions

- Records for values, final classes, Google Java Style (Spotless:
  `./gradlew spotlessApply`), `-Werror`, NullAway at ERROR for package `firstcert`
  (use JSpecify `@Nullable`).
- Errors: unchecked exceptions with a reason enum, never swallowed, logged once
  with MDC (keys: worker, unit, epoch, job). Malformed input is counted as
  rejected and never crashes the process.
- Fields shared by threads have `@GuardedBy` (from `error_prone_annotations`), which Error Prone checks.
- Commands that run until they are stopped use `GracefulStop`: exit code 0 after SIGTERM.
- Config only from environment variables `FC_*` (see `Config`). Secrets never
  in files, commits or logs.
- Results go to `results/raw/<kind>/`; every result file carries `env` (aws|local), `git_sha` and `run_id`.
  In app only `ResultFiles` writes them, for shell scripts `save-result`; `results-check` refuses files without the three.
- Docker/GHCR image names are lowercase: `ghcr.io/nirmalraj142007-byte/firstcert`.
- Brands are matched on `NormalizedName.skeleton`, the Tranco check on the ASCII
  registrable domain. The index hash base, the delete-key SipHash key and the Tranco fingerprint key are random
  per build and secret: they exist only in memory and in the private `*.fcix` file;
  never log, print, serve or commit them.
- CLI: command output on stdout, JSON logs on stderr. `:app:run` runs in the repo root.
- Pipeline: tile ranges are [from, to); an `AlertSink` is called by several threads at once;
  long-running loops check for a stopped run and do not rely on the interrupt alone.
- Database: all writes go through `Db.transaction`. `done_upto` (exclusive) moves only in the
  transaction that stores the alerts, conditioned on lease epoch and previous `done_upto`; on
  `FencedCommitException` drop the unit. `alerts` has one row per job, certificate, brand and registrable domain for FirstCert (others: above). Applied migrations are never edited: add a new `V<n>__`.
- `DbProxy` in the tests cuts connections to the real PostgreSQL around a COMMIT.
- Tests that need PostgreSQL use `TestDb` (Testcontainers, `postgres:17`) and a job of their own.
- Summaries and charts in `results/` come only from `results/raw` through `scripts/regen.py`
  (`make results`; CI runs `make results-check`). Every prediction of preregistration.md stands beside its result in
  `results/predictions.csv`, missed ones too. `scripts/bench.py`, `jol_report.py` and `jfr_local.sh` need a clean commit; nothing else
  may run during `make bench`.
- Never commit or send a `.jfr` file: it holds environment variables, so the database password. Text summaries only; `jfr_local.sh`
  looks for the password in them, CI refuses tracked recordings.
- CT specs and log choice: docs/logs.md.
- Commit messages: `phase <n>: <summary> (R..)`.
