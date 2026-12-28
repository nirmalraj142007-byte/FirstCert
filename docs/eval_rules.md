# Evaluation rules

Written before the window opens and before any detector has seen a day of it. After the freeze (tag
`frozen-v1`) neither these rules nor the sources change. Times are UTC. `docs/feeds.md` describes the
sources.

## Window

Listings first seen from 1 January 2027 00:00 to 15 January 2027 23:59.

Tuning uses only log entries of 10 December 2026, 00:00 to 06:00, never anything from 1 January on.

## Listing sources

PhishStats, phishunt, PhishTank, OpenPhish and CERT Polska. The list is final after the freeze. Google
Safe Browsing is never a listing source.

| source | listing time |
|--------|--------------|
| PhishStats | `date` |
| phishunt | `first_seen`; rows with `ct_only` = true are left out |
| PhishTank | `submission_time` |
| OpenPhish | the first poll that shows the entry; worst case see below |
| CERT Polska | `InsertDate`, also if the entry is withdrawn later |

- The earliest listing of a registrable domain is the earliest of these times over all sources and all
  its hosts.
- OpenPhish gives no times. Its worst case is the earlier of (first poll that shows the entry - 12 h)
  and the previous successful poll (status `ok` or `not_modified`). Lead times are computed with the
  worst case; those with the first poll itself are shown as a sensitivity.
- Entries that come and go between two polls are missed. GitHub starts only a few of the scheduled polls
  a day, with gaps of several hours. This can only happen in phishunt, PhishTank and OpenPhish, which
  show what is active, and in PhishStats when a poll reaches its page cap.
- Restricted feeds (PhishStats, PhishTank, OpenPhish, Safe Browsing) are published only as totals, never
  as hosts, domains or URL hashes.

## Evaluation set

The registrable domains

1. first listed inside the window by any listing source,
2. not on the pinned Tranco list (382KL),
3. whose earliest certificate, by its minimum embedded SCT time, is inside the window,
4. with no certificate older than 30 days before the listing.

It is reported in two groups that do not overlap:

- **Main group**: listed by at least one of PhishStats, phishunt, PhishTank and OpenPhish. The headline
  numbers and the pre-registered predictions are about this group.
- **CERT Polska group**: listed by CERT Polska alone. It gets its own numbers because that list targets
  Polish users, for whom a watchlist of worldwide popular domains is less suitable, and because it is
  larger than the other sources together and would decide the headline.

The numbers for both groups together are shown beside them.

## Lead time

Lead = earliest listing time - earliest SCT time of the domain's certificates.

## Ranking and cut

- Every detector is ranked in the same way: one place per **registrable domain** and day, with the best
  score of its alerts on that day. K counts these domains, not alerts, names or certificates.
- Equal scores are ordered by the SHA-256 of `firstcert-tie-break-v1:` + registrable domain (ASCII,
  lowercase), the smaller hash first, for every detector alike.
- K = 500 a day for each detector.
- Theta is the score and the hash of the K-th domain together, compared in that order. It is taken for
  each detector on each replayed day (1, 2 and 3 January). Other days use the median of the three; the
  smallest and the largest are the sensitivity.
- The headline cut is K x c, and the result for plain K = 500 is always shown beside it. c is the
  coverage: the share of evaluation domains whose earliest certificate carries an SCT from a log that
  FirstCert reads (sycamore2027h1, parcelyard2027h1). It is measured from the SCTs embedded in those
  certificates; phase 24 does this and uses it.
- A domain is **caught** if one of its certificates has an SCT time at least 6 hours before the listing
  and a place not behind theta: a higher score, or the same score and a hash that is not larger. The
  same is reported for 1 hour.

## Detectors

- FirstCert, frozen at `frozen-v1`.
- Baselines keep their own scores. phishing_catcher stores scores of 65 and more, and gets its extra 10
  points for certificates issued by Let's Encrypt, which the original adds outside its scoring function.
- phishing_catcher with the top-500 list, and dnstwist, as in preregistration.md. The top-500
  phished-brand list is the 500 most frequent targeted brands in phishunt's `company` and in PhishStats
  titles, first seen from 14 to 31 December 2026, mapped to watchlist labels. The poller keeps the
  titles in the private store; later ones are stored too but not used for the list.
- Null baseline: every new certificate, ranked in a random order with seed 20261219.
