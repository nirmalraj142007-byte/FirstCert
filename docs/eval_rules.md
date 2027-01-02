# Evaluation rules

Written before the window opens and before any detector has seen a day of it. After the freeze (tag
`frozen-v1`) neither these rules nor the sources change. One exception, amendment 6 of 2 January 2027,
changes what two other tools store, not how anything is ranked. Times are UTC. `docs/feeds.md` describes the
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
| OpenPhish | the first commit of github.com/openphish/public_feed that shows the host; worst case see below |
| CERT Polska | `InsertDate`, also if the entry is withdrawn later |

- The earliest listing of a registrable domain is the earliest of these times over all sources and all
  its hosts.
- OpenPhish gives no times, but its public repository has one commit every 12 hours. The time of a host is
  that of the first commit that shows it, over the whole history; the worst case is the commit before it.
  Lead times are computed with the worst case; those with the first commit itself are shown as a
  sensitivity. Our own polls of OpenPhish are not used for times (amendment 4).
- Entries that come and go between two polls are missed. GitHub starts only a few of the scheduled polls
  a day, with gaps of several hours. This can only happen in phishunt and PhishTank, which show what is
  active, and in PhishStats when a poll reaches its page cap. An OpenPhish entry can be missed only if it
  comes and goes between two commits.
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

The headline counts all evaluation domains. Every headline number has two more beside it: **own domains**
and **hosting**, the domains whose public suffix is in the private part of the Public Suffix List, such as
vercel.app.

Rules 1 and 2 need no certificates. If more than 3,000 domains of the main group meet them, only a random
3,000 are looked up (rules 3 and 4) and evaluated; of the CERT Polska group 1,000:
`random.Random(20270103).sample(sorted(domains), limit)` in Python 3.12, for each group. crt.sh is too slow
for more. The number before the draw is reported.

## Lead time

Lead = earliest listing time - earliest SCT time of the domain's certificates.

## Ranking and cut

- Every detector is ranked in the same way: one place per **registrable domain** and day, with the best
  score of its alerts on that day. K counts these domains, not alerts, names or certificates.
- Equal scores are ordered by the SHA-256 of `firstcert-tie-break-v1:` + registrable domain (ASCII,
  lowercase), the smaller hash first, for every detector alike.
- There are two measures, with the same rules for cut and theta and the same K for every detector
  (amendment 5). Both count all evaluation domains.
  - **Main number**: K = 2,000 alerts a day. FirstCert is ranked with hosting included.
  - **Original measure**: K = 500 alerts a day, always shown right beside the main number. The 500 places of
    FirstCert go to own domains only; it leaves out hosting before ranking, so every evaluation domain on
    hosting is missed.
- **The main number was changed from 500 to 2,000 alerts a day on 29 December 2026, after the rehearsal on two
  December slices had been seen** (FirstCert caught 2 of 45 test domains at 500 a day and 12 of 45 at 2,000).
  Every place that shows the main number says so. The predictions in preregistration.md are about K = 500.
- An alert is one place, so one registrable domain a day. The number of alerts a day is printed beside every
  percentage.
- The other detectors keep their normal ranking, hosting included, in both measures. Each is also shown at 500
  with FirstCert's own-domains-only filter.
- **Goal**: at 2,000 alerts a day FirstCert catches at least 3 times as many domains of the main group as the
  best other detector (phishing_catcher, with the top-500 list, dnstwist, null baseline). The ratio is shown with
  a 95% interval: 10,000 bootstrap samples of the evaluation domains (`numpy.random.default_rng(20270103)`), the
  2.5% and 97.5% points. Every sample counts all detectors on the same domains and takes the best other one anew;
  if the others catch 0 in it, its ratio is infinite. The goal is met if the ratio is at least 3; whether the
  lower end of the interval is at least 3 is said beside it. If the others catch 0 of the evaluation domains,
  only counts are shown and no ratio.
- Theta is the score and the hash of the K-th domain together, compared in that order. It is taken for
  each detector on each replayed day (1, 2 and 3 January). Other days use the median of the three; the
  smallest and the largest are the sensitivity.
- **Quiet days**: if a replay day has fewer than 500 own domains or fewer than 2,000 domains at or above
  FirstCert's floor of 2.80, that is said beside the result, and the floor is that day's cut in the measure
  concerned: every domain at or above it counts as having a place.
- The cut is K x c in both measures, and the result for plain K is always shown beside it. c is the
  coverage: the share of evaluation domains whose earliest certificate carries an SCT from a log that
  FirstCert reads (sycamore2027h1, parcelyard2027h1). It is measured from the SCTs embedded in those
  certificates; phase 24 does this and uses it.
- A domain is **caught** if one of its certificates has an SCT time at least 6 hours before the listing
  and a place not behind theta: a higher score, or the same score and a hash that is not larger. The
  same is reported for 1 hour.

## Detectors

- FirstCert, frozen at `frozen-v1`.
- Baselines keep their own scores. phishing_catcher gets its extra 10 points for certificates issued by
  Let's Encrypt, which the original adds outside its scoring function.
- What the baselines store (amendment 6): phishing_catcher scores of 100 and more, phishing_catcher with the
  top-500 list 120 and more, dnstwist everything it finds; one row, the best, for each registrable domain and
  day in a work unit. Before, both phishing_catcher versions were to store 65 and more for every certificate,
  which is about 9.8 million rows a day.
- **Safety rule** (amendment 6): for each replay day and each detector, at least 2,000 different domains must be
  above its floor (`job floors`). If not, that day is replayed for it with a lower floor. dnstwist has no floor,
  and that of FirstCert is frozen: for FirstCert the rule for quiet days above applies.
- Evaluation domains are always scored directly from their certificates, never from stored rows. So a score
  below a floor is still known.
- phishing_catcher with the top-500 list, and dnstwist, as in preregistration.md. The top-500
  phished-brand list is the 500 most frequent targeted brands in phishunt's `company` and in PhishStats
  titles, first seen from 14 to 31 December 2026, mapped to watchlist labels. The poller keeps the
  titles in the private store; later ones are stored too but not used for the list.
  Every brand of the list counts at least 70 points and its typos 70 (amendment 6), also the 16 that
  phishing_catcher itself knows with fewer.
- Null baseline: every new certificate, ranked in a random order with seed 20261219.

## Quality check

For the replayed days (1, 2 and 3 January), so that recall is not the only number:

- Of the first 2,000 and of the first 500 domains of each detector on each day (for FirstCert the full ranking
  and the own domains, as in the two measures): the share that Google Safe Browsing or any of the
  five feeds lists by 15 January 23:59. Safe Browsing is asked about `http://<domain>/` and the name that
  gave the domain its place. It is still no listing source for recall. Only shares are published.
- 50 random names of each detector, drawn from its 1,500 places of the original measure on the three days
  (seed 20270103), each with its domain. The names of all detectors are shuffled together, a name drawn twice is shown once, and the
  owner labels each as phishing, harmless or unclear without seeing the detector or its score. The counts
  are published for each detector.

## Amendment 6 (2 January 2027)

**The window had already begun when this was written.** No January result had been looked at: no detector had
processed a log entry of 1 January or later, and no recall had been computed. The floors were chosen from
counts on log entries of 10, 26 and 31 December. The amendment changes what is stored, not the ranking: a domain
below the floor could not be among the first 2,000 of a day on which 2,000 others are above it, and that is
checked for every day. The points of the top-500 version do change its scores, in its favour.
