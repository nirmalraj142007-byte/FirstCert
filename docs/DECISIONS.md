date | phase | decision | reason
2026-12-19 | 0a | Error Prone pinned to 2.48.0 | NullAway 0.12.15 fails with Error Prone 2.49+ (NoClassDefFoundError DescendantOf); 2.48.0 is the newest that works on JDK 25
2026-12-19 | 0a | google-java-format 2.0.0 instead of 1.37.0 | 1.37.0 fails inside Spotless on JDK 25 (InvocationTargetException); 2.0.0 works
2026-12-19 | 0a | JUnit 5.13.4, Logback 1.5.38, Flyway 11.20.3, NullAway 0.12.15 kept on the plan's series | Newer majors exist (JUnit 6, Logback 1.6, Flyway 13, NullAway 0.14) but the plan names these series
2026-12-19 | 0a | Testcontainers 2.0.5 (artifact testcontainers-postgresql) | Latest stable; 2.x renamed the postgresql module artifact
2026-12-19 | 0a | Wrapper generated from a downloaded Gradle 9.9.4 with checksum verified | No gradle on the machine
2026-12-21 | 0b | Frontend is lean React + TypeScript + Tailwind (Vite) | owner decision (OQ1); +2.0 h, buffer 4.0 h
2026-12-21 | 0b | TypeScript 6.0.3 instead of 7.1.2 | typescript-eslint 8.76.0 supports TypeScript <6.1.0 only; the Vite template's 7.x would break lint
2026-12-21 | 0b | web/ lint is ESLint (typescript-eslint, react-hooks), not the template's oxlint | owner spec; oxlint is not in the allowed library list
2026-12-21 | 1 | Fixtures: five full data tiles plus one partial, plus matching level-0 hash tiles | The prompt's "tiles 0..3" (1,024 entries) contradicts its "1,280 entries"; five full tiles give 1,280; hash tiles let tests check leaf hashes against the log
2026-12-21 | 1 | Records with byte[] components carry @SuppressWarnings("ArrayRecordComponent") | The phase-1 interface specifies byte[] fields; Error Prone flags them under -Werror; equals() compares arrays by identity
2026-12-21 | 1 | An oversized entry (> 64 KiB) whose framing is intact is rejected alone; other framing errors reject the rest of the tile | Keeps the remaining entries of a tile; an oversized length prefix that runs past the tile is still a rest-of-tile OVERSIZED rejection
2026-12-21 | 1 | LeafDecoder.Rejected also carries the first rejected log index; decode has a (tile, firstIndex, width) overload | Later phases need to know which indices are missing; width sets the count of a rest-of-tile rejection (the two-argument form assumes 256)
2026-12-21 | 1 | MalformedEntryException.Reason adds BAD_CERTIFICATE | Dedupe.dedupeKey needs a reason for a well-framed entry whose DER does not parse
2026-12-21 | 1 | CtFetchException (reason enum) is the base of TileNotFoundException and LogUnavailableException; other statuses incl. 3xx are UNEXPECTED_STATUS; status 0 means no HTTP response | Errors are unchecked with a reason enum; tlog-tiles forbids redirects
2026-12-21 | 1 | Logs go to stderr; CLI output goes to stdout | `tail --once` must print exactly 256 lines; JSON logs on stdout would mix with them
2026-12-21 | 1 | `logs growth` samples every candidate log by default and writes results/raw/log_growth/<run_id>.csv (columns log,time,tree_size,env,git_sha,run_id) plus <run_id>.summary.json | The second log is chosen by volume, so all candidates are measured; the flat file names follow the phase-1 prompt rather than the <kind>/<run_id>/ directory form
2026-12-21 | 1 | FC_GIT_SHA config (fallback: git rev-parse HEAD, "-dirty" if the tree has changes); :app:run runs in the repository root | Results need git_sha inside Docker too; data/ and results/ paths are relative to the root
2026-12-23 | 1 | Second log confirmed: parcelyard2027h1 (Google) | Highest entries/day of the non-Let's Encrypt candidates in growth run 20261223T000735Z-beaac4 (20.33 M vs 20.27 M for plumbersarms2027h1, a 0.3% lead); the first run was cut off by a shutdown after 3 rounds and discarded
