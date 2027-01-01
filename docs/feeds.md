# Phishing feeds

What `scripts/poll_feeds.py` reads and writes. Terms were read on 2026-12-25; they can change.

## Public and private

| source | stored in | why |
|--------|-----------|-----|
| phishunt | public `data` branch | CC0 |
| CERT Polska | public `data` branch | any use by anyone is allowed |
| PhishStats | private repository | no redistribution without written permission |
| OpenPhish community | private repository | no distribution to third parties without written permission |
| PhishTank | private repository | no clear right to republish (see below) |
| Safe Browsing results and sample | private repository | owner's rule; non-commercial use |
| New domains of hagezi/nrd, as hashes | private repository | owner's rule; the list is GPL-3.0 |

The private repository is `nirmalraj142007-byte/firstcert-feeds`, written with the deploy key in the
secret `FEEDS_DEPLOY_KEY`. The public branch also gets `cron.csv` and, for every source, the row
counts of each poll; the number of hosts Safe Browsing lists is left out. Without the deploy key the
restricted sources and Safe Browsing are not requested. Hosts are never printed in the Actions logs.

Anything published from restricted sources is a total (counts, rates), never a host or a URL hash.

## Attribution

- **phishunt**: data from [phishunt.io](https://phishunt.io/), CC0 1.0.
- **CERT Polska**: data from the [Warning List](https://cert.pl/en/warning-list/) of CERT Polska
  (NASK-PIB). They do not take part in this project and do not endorse it.
- **PhishStats**: data from [PhishStats](https://phishstats.info/).
- **OpenPhish**: data from the [OpenPhish](https://openphish.com/) community feed.
- **PhishTank**: data from [PhishTank](https://phishtank.org/), operated by Cisco Talos; its site
  names CC BY-SA 2.5.
- **Google Safe Browsing**: advisory provided by Google. Google works to provide the most accurate
  and up-to-date information about unsafe web resources, but cannot guarantee that it is complete and
  error-free: some risky sites may not be identified, and some safe sites may be identified in error.

## Summary

| source | timestamp field | stored to | publisher updates | requests |
|--------|-----------------|-----------|-------------------|----------|
| PhishStats | `date`, UTC | second | every 90 min | at most one poll of 5 pages per 90 min |
| phishunt | `first_seen`, ISO 8601 | second | hourly (its API page); `Last-Modified` has moved sooner | every run |
| OpenPhish community | none | - | every 12 h | every run |
| PhishTank | `submission_time`, ISO 8601 | second | hourly | at most once an hour |
| CERT Polska | `InsertDate`, ISO 8601 | second | minutes (asks users to update every 5 min) | every run |
| Safe Browsing v4 | none (not a listing source) | - | - | every run |

## How exact the listing times are

GitHub starts only about 5 of the 96 scheduled runs a day (see STATE.md). What that means:

- **PhishStats, phishunt, PhishTank, CERT Polska**: the feed gives every entry its own time, to the second, and
  `first_seen` is that time. It does not depend on when we poll, so rare polls do not make it less
  exact. phishunt and PhishTank list only what is active or online now, so an entry that comes and
  goes between two polls is missed; what is stored still has the right time.
  CERT Polska keeps every entry for 6 months, so nothing is missed there.
- **OpenPhish**: no times. An entry is new in the first poll that shows it. Its worst-case (earliest
  possible) listing time is the earlier of that poll minus 12 hours, the publisher's update interval,
  and the previous successful poll. A poll is successful with status `ok` or `not_modified`; use
  `polled_at` in `data/polls.csv`. Rows with `backfill` true were listed at an unknown earlier time.
  `resolution_s` (43,200) is only the publisher's interval, not this bound.

Since amendment 4 the evaluation does not use our polls of OpenPhish: its public repository
(`github.com/openphish/public_feed`) has a commit every 12 hours, and `scripts/openphish_history.py` takes the
first commit that shows a host; the worst case is the commit before it (docs/eval_rules.md). The hosts stay
private, although the repository is public: OpenPhish forbids passing them on.

## First run on GitHub (2026-12-25 15:58 UTC, backfill)

| source | answered | entries in feed | rows stored | new hosts a day, 19 to 25 Dec (25 partial) |
|--------|----------|-----------------|-------------|--------------------------------------------|
| PhishStats | yes, with the key | 500 (the newest only) | 495 | 104, 130, 25, 24, 24, 25, 9 |
| phishunt | yes | 747 | 747 | 18, 14, 10, 9, 11, 32, 7 |
| OpenPhish | yes | 297 | 297 | no dates |
| PhishTank | yes | 40,099 | 40,097 | 94, 62, 6, 9, 11, 10, 2 |
| Safe Browsing | not asked: no key | - | - | - |

New registrable domains a day over the three dated sources (FirstCert's normalizer, Guava public
suffix list): 104, 102, 24, 34, 27, 36, 11; without domains on the Tranco list: 101, 99, 24, 32, 27,
36, 11. A backfill shows only entries still listed (phishunt, PhishTank), so past days are
undercounted, and OpenPhish is not in these figures.

## PhishStats

- URL: `https://api.phishstats.info/api/phishing?_sort=-date&_size=100&_p=<page>`; the key from the
  secret `PHISHSTATS_KEY` goes in the `X-API-Key` header. Without it the source is skipped.
- The older `https://phishstats.info/phish_score.csv` was retired in 2025 and answers 410.
- API docs: https://phishstats.info/api-docs: 150 requests a day with a free key, data refreshed
  every 90 minutes. The poller reads newest first until a page holds nothing new, at most 5 pages
  every 90 minutes: 80 requests a day at most. Status `ok_page_cap` means all 5 pages were new, so
  entries may have been missed.
- Titles: the page title of every entry goes to the private store, `data/phishstats_titles/`, with
  `host`, `url_sha256`, `first_seen`, `title` and `polled_at` (empty if the feed has none). They are for
  the top-500 list of phished brands, which uses only 14 to 31 December 2026. Entries since 14 December
  2026 are fetched once, oldest first, with at most 60 requests a day besides the 80 of the polls;
  `phishstats_titles` in polls.csv counts them. This adds no rows to `data/phishstats/`.
- The first poll takes the newest 500 entries only, not the whole history.
- Terms: https://phishstats.info/terms (June 2026): no sharing or redistribution of raw data feeds
  without written permission.

## phishunt

- URL: `https://phishunt.io/feed.json`
- Terms: https://phishunt.io/tos/: feeds are CC0 1.0, attribution appreciated; 10 requests per second
  per address. They also forbid calling a domain confirmed phishing only because it is listed.
- Fields used: `url`, `company`, `first_seen`, and the `malicious_*` flags. `ct_only` is true when
  none of Google, OpenPhish, PhishTank, TweetFeed and urlscan flags the entry.
- The feed holds the entries that are active now. It supports `Last-Modified`.
- The API `https://phishunt.io/api/v1/domains` (20 requests in 10 s, `limit` up to 1000, `offset` up to
  10,000) also lists only what is online. Its `since` looks at the last check, not at `first_seen`.
- Part of it comes from OpenPhish and PhishTank; phishunt releases its own feed as CC0.

## OpenPhish community

- URL: `https://openphish.com/feed.txt`, which redirects (302) to
  `https://raw.githubusercontent.com/openphish/public_feed/refs/heads/main/feed.txt`
- Terms: https://openphish.com/terms.html: personal, academic and research use; no commercial use;
  no distribution of the information to third parties without written permission.
- One URL per line, no time: `first_seen` is empty and the publisher updates every 12 hours
  (43,200 s), and rare polls make the listing time less exact still: see "How exact the listing times
  are". Supports `ETag`.

## PhishTank

- URL: `http://data.phishtank.com/data/online-valid.csv`, which redirects to https and then to
  `cdn.phishtank.com`
- Terms: https://phishtank.org/terms.php holds "Archived Terms of Use" and points to Cisco's General
  Terms. The archived text says the "Data" is available for commercial use without charge, offers the
  Site and Service for personal use and forbids distributing the rights received; the site shows a
  CC BY-SA 2.5 licence. Cisco's General Terms (version 6.0) do not mention PhishTank and grant no
  right to republish. Because publishing cannot be undone, PhishTank is treated as restricted.
- Without an application key: 75 downloads in 3 days (`x-request-limit`), so the poller asks once an
  hour, not on every run. It asks for a descriptive User-Agent and supports `ETag`.
- `first_seen` is `submission_time`. The feed lists verified entries, so an entry can appear later
  than that time says.

## CERT Polska (Warning List)

- URL: `https://hole.cert.pl/domains/v2/domains.json`, a JSON list with `DomainAddress`, `InsertDate`
  and `DeleteDate`; about 23 MB, 129,552 domains of the last 6 months on 2026-12-28. Supports `ETag`.
- Terms: "Data usage policy" on https://cert.pl/en/warning-list/ (read 2026-12-28): "may be used by any
  user for any purpose, including commercial purposes", no attribution needed. Naming the source must
  not suggest cooperation or endorsement, and names and logos must not mislead.
- It lists domains that trick Polish internet users: 300 to 2,000 a day in December 2026. The evaluation
  reports it as its own group (docs/eval_rules.md).
- It gives domains, not URLs: `url_sha256` is the SHA-256 of `http://<domain>/`. A domain that is listed
  again keeps its first time. Withdrawn entries (`DeleteDate`, 50 on 2026-12-28) are stored like others.
- Its hosts do not enter the Safe Browsing sample.

## Google Safe Browsing (Lookup API v4)

- URL: `https://safebrowsing.googleapis.com/v4/threatMatches:find`, key in the `X-Goog-Api-Key`
  header (Google's documentation shows the `key` query parameter; the header is the general Google
  API form and keeps the key out of URLs). Up to 500 URLs per request.
- Terms: https://developers.google.com/safe-browsing/terms: non-commercial use only; results shown to
  users need attribution and a notice that they are not guaranteed.
- Never a source of listing times. It only checks a fixed random sample of hosts.
- The check asks about the host's root URL (`http://host/`), because full URLs are not stored. A
  listing of one page on a host does not show up, so "not listed" means "root not listed".

## New domains (hagezi/nrd), for a later version only

- URL: `https://raw.githubusercontent.com/hagezi/nrd/main/domains/nrd7.txt`, the domains registered in the
  last 7 days, about 50 MB, replaced once a day without a history. The repository is GPL-3.0.
- Fetched on the first run of a UTC day; a failed fetch is tried again on the next run. No detector and no
  rule of the evaluation uses it (amendment 5).
- `data/nrd/<YYYY-MM-DD>/<HHMM>.bin.gz` in the private repository: the domains that no earlier file has. Gzip
  of `FCNRD001`, the fetch time in seconds (8 bytes), the number (4 bytes) and for each domain the first 8 bytes
  of the SHA-256 of its lowercase name, ascending; all big endian. `poll_feeds.read_new_domains` reads it.
- The first file (`backfill` true) has the domains of about 7 days. From then on the fetch time is at most
  about a day after the list first showed a domain, more if no run was started on a day.

## Layout (the same in both places)

- `data/<source>/<YYYY-MM-DD>/<HHMM>.csv`: rows new in that poll. A `(source, host, url_sha256)` is
  written once. `url_sha256` is the SHA-256 of the URL as the feed writes it. No full URL is
  stored, and no page content except PhishStats titles, which are private.
- `data/polls.csv`: one line per source and run: status, rows in the feed, rows written, `backfill`
  (true for a source's first rows: everything already listed, not newly listed) and resolution. The
  public file has a line for every source, the private one for the restricted sources.
- `data/state.json`: ETags and the time of each source's last request.
- Public only: `data/cron.csv`: `scheduled_at`, `started_at`, `delay_s`, trigger and `missed_slots`.
- Private only: `data/sb_sample.csv` and `data/sb_checks.csv`, the sample and its checks.

## Schedule

The workflow is scheduled for minutes 7, 22, 37 and 52. GitHub starts scheduled runs late and
sometimes not at all, so the interval between polls is **not** exactly 15 minutes. `scheduled_at` is
the latest of those minutes before the start; a run more than 15 minutes late counts for the later
slot and the earlier one shows in `missed_slots`. Time differences must come from `polled_at`.

## Safe Browsing sample

A host enters the sample when `int(sha256(host)[:8], 16) % 1000 < 25`, until 200 are in it, and only
if it was first listed from 2027-01-01 00:00 UTC on. The first listing is the earliest `first_seen`
over all sources except CERT Polska; without one, the time of the poll that first saw it. A host that was already there
in a backfill without a time is left out. Sampled hosts are checked on every run while they are less
than 48 hours old. Before 2027-01-01 a run only tests the key with Google's test page.
