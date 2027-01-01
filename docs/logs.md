# CT logs (phase 1)

Specs followed: c2sp.org/static-ct-api (redirects to v1.1.0), c2sp.org/tlog-tiles (v1.0.0),
c2sp.org/tlog-checkpoint and c2sp.org/signed-note, all read on 2026-12-21. Where the prompt and
a spec differ, the spec wins and the difference is listed below.

## Log list

`data/ct/log_list.json` is https://www.gstatic.com/ct/log_list/v3/log_list.json as downloaded
on 2026-12-21 (list version 101.5, log_list_timestamp 2026-12-20T13:43:14Z). Only
`operators[].tiled_logs[]` is read. A log's short name is the last word of its description,
lower-cased (e.g. `sycamore2027h1`).

## Selection rule

1. State `usable` (`qualified` logs such as Sectigo Monument/Statue and HARICA Selene are out).
2. The temporal interval contains 2027-03-19 (start inclusive, end exclusive).
3. Pick one Let's Encrypt log and the highest-volume log of any other operator, where volume is
   entries/day measured by `firstcert logs growth` (step 8).

`firstcert logs candidates --at 2027-03-19` lists the 11 logs that pass rules 1-2:
parcelyard2027h1, plumbersarms2027h1 (Google); sycamore2027h1, willow2027h1 (Let's Encrypt);
luoshu2027 (TrustAsia); tuscolo2027h1, trastevere2027h1 (Geomys); halloumi2027h1,
gouda2027h1 (IPng); eszigno2027h1 (Microsec); aquamarine2027h1 (GoDaddy).

## Choice

- **Let's Encrypt: sycamore2027h1** (monitoring prefix
  https://mon.sycamore.ct.letsencrypt.org/2027h1/). Of the two Let's Encrypt candidates it grew
  faster in a two-sample check on 2026-12-21 at about 11:03 UTC: +10,561 entries against
  willow2027h1's +9,705, with samples about 20 s apart. The test fixtures come from this log.
- **Other operator: parcelyard2027h1 (Google), confirmed 2026-12-23** by the 60-minute growth
  run below (monitoring prefix
  https://storage.googleapis.com/parcelyard2027h1.prod.certificate.transparency.goog/).

### Growth run 20261223T000735Z-beaac4

`logs growth --minutes 60`, 2026-12-23 00:07 to 01:07 UTC, env local, git_sha cdeb05c: 61
samples per log, 0 errors. Files: `results/raw/log_growth/20261223T000735Z-beaac4.csv` and
`.summary.json`.

| Log | Operator | Entries added | Entries/day |
|-----|----------|--------------:|------------:|
| sycamore2027h1 | Let's Encrypt | 864,978 | 20,762,459 |
| parcelyard2027h1 | Google | 847,190 | 20,334,351 |
| plumbersarms2027h1 | Google | 844,520 | 20,270,316 |
| willow2027h1 | Let's Encrypt | 833,383 | 20,009,413 |
| tuscolo2027h1 | Geomys | 723,927 | 17,380,998 |
| gouda2027h1 | IPng Networks | 695,597 | 16,705,270 |
| halloumi2027h1 | IPng Networks | 468,562 | 11,251,598 |
| eszigno2027h1 | Microsec | 459,374 | 11,033,331 |
| luoshu2027 | TrustAsia | 419,204 | 10,064,010 |
| trastevere2027h1 | Geomys | 341,159 | 8,191,484 |
| aquamarine2027h1 | GoDaddy | 240,505 | 5,776,875 |

The rule picks parcelyard2027h1, but its lead over plumbersarms2027h1 is only 0.3% (2,670
entries in the hour), so the two are practically tied and another hour could order them the other
way. Both are Google logs, so the operator does not depend on the tie. The rates come from one
hour (00:07 to 01:07 UTC) scaled to a day; they are not a measured daily volume.

## Fixtures

`ct/src/test/resources/tiles/sycamore2027h1/` uses the server's path layout:

- `checkpoint`: tree size 1,945,694,849 = 7,600,370 × 256 + 129.
- `tile/data/x007/x600/365` … `369`: five full data tiles (1,280 entries).
- `tile/data/x007/x600/370.p/129`: the partial data tile of that checkpoint (129 entries).
- `tile/0/...`: the level-0 hash tiles for the same six data tiles. The tests check that every
  decoded leaf hash equals the log's own hash.
- `tile/1/x029/688.p/242`, `tile/2/115.p/248`, `tile/3/000.p/115`: the higher hash tiles that lead
  from there to the checkpoint's root (added on 2027-01-01, `fixtures hash-tiles`).

The prompt asked for "tiles 0..3 (full)" (4 tiles, 1,024 entries) and also for "1,280 entries".
These two numbers disagree, so the fixture keeps five full tiles, which gives the stated 1,280.

## Spec notes and differences from the prompt

- Data tiles live at `tile/data/<N>[.p/<W>]` (static-ct-api); tlog-tiles' generic
  `tile/entries/` path does not apply to CT. `<N>` uses zero-padded 3-digit elements, all but
  the last prefixed with `x` (1234067 → `x001/x234/067`). The prompt agrees.
- `TileLeaf` = `TimestampedEntry` || (precert only) `ASN.1Cert pre_certificate` ||
  `Fingerprint certificate_chain<0..2^16-1>`. In RFC 6962, `LogEntryType` is a uint16 and
  `TimestampedEntry` includes the `CtExtensions` vector (which holds `leaf_index` in static
  CT logs). The leaf hash covers the `TimestampedEntry` only, never the `pre_certificate` or the
  chain.
- Clients SHOULD send `Accept-Encoding: gzip, identity`, and MUST handle gzip even when they did
  not ask for it. TileClient does both.
- tlog-tiles: "The resources defined in this document MUST NOT serve redirect responses." The
  client does not follow redirects: a 3xx is a `CtFetchException(UNEXPECTED_STATUS)`.
- Clients MUST NOT fetch arbitrary partial tiles without verifying a checkpoint that requires
  them. `CheckpointVerifier` does that. `tail` uses only full data tiles; partial hash tiles are
  read only for the checkpoint that needs them, and every hash is proven.
- The name of a log in its checkpoint is its submission prefix without scheme and trailing slash.
  Key id: SHA-256(name || 0x0A || 0x05 || log id), first 4 bytes. Signature: timestamp (uint64)
  and a TLS DigitallySigned over the RFC 6962 TreeHeadSignature (version 0, type 1, timestamp,
  size, root).
- A log may delete a partial tile once the full one exists. The first hashes of the full tile are
  the same.
- The live checkpoint carries four signature lines, among them a `grease.invalid` line and an
  ML-DSA-44 cosignature of about 2.4 KB. signed-note says to ignore unknown keys.
  `Checkpoint.parse` keeps all of them, and `CheckpointVerifier` picks the log's RFC 6962
  (type 0x05) signature by key name and key ID.
- tlog-tiles lets a log list several URL prefixes, but the Chrome list gives one
  `monitoring_url` per log. Logs may also prune old tiles.
- Observation: all 256 entries of a recent Sycamore tile carry the same timestamp, because
  Sunlight-style logs sequence in batches.
