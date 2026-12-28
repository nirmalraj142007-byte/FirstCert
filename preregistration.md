# Pre-registered predictions (committed 2026-12-21, before any measurement)

- Index: >= 50k names/s per core at 200k brands for exact + typo paths; approximate path p50 <= 40 us per name; naive <= 200 names/s.
- Memory: compact index <= 200 MB at 200k brands vs >= 600 MB for HashMap<String,int[]>.
- Recall at >= 6 h, K = 500: FirstCert 20-40%; phishing_catcher 5-15%; + top-500 10-25%; dnstwist <= 5%; null ~ 0.
- Replay: ~10k entries/s per t4g.small, network-bound; 4 workers >= 3.3x one.
- Node kill: recovery <= 15 s; 0 lost, 0 duplicated.
- Embarrassing: FirstCert under 1.5x phishing_catcher + top-500; more than 5,000 alerts/day with under 5% precision at K; under 2x at 4 workers; N under 100.
- Amendments: (none yet; the evaluation-set rule is added on day 13, before the window opens).
- Amendment 2026-12-28: evaluation rules as in docs/eval_rules.md, committed before the window opens.
- Amendment 2 (2026-12-28): it follows the first tuning result on the dev slice of 10 December 2026 (run 20261228T114347Z-31281f) and was written knowing that result. It was written before any recall was computed and before the window opens. The predictions above are not changed.
  - Why: rule 1 made 17,567 of 200,000 brands stopwords, most of them only because of APPROX matches, and with the rank weight only brands up to rank 12 could reach a place among 500 domains a day.
  - A: rule 1 suppresses single match classes of a brand (exact as a whole word or touching a keyword, exact inside a word, typo, approximate) instead of the whole brand. The limits (more than 2,000 alerts a day, Tranco rank above 1,000) and all other rules stay.
  - B: the rank weight is one of three variants: V0 = 1 / log10(rank + 9), V1 = max(0.5, 1 - 0.1 x log10(rank)), V2 = 1.0 / 0.9 / 0.8 / 0.6 for the watchlist tiers 100 / 1,000 / 10,000 / 200,000. V1 is the default. V0 or V2 replaces it only if, among the first 125 domains of the 6 hours of the dev slice, it finds at least 3 more positives than V1 overall and not fewer among the positives outside CERT Polska; if both qualify, the one with more, if equal V2. There are 53 positives, 15 of them outside CERT Polska.
  - C: equal scores are ordered by a hash of the domain, in the same way for every detector, also at the cut.
  - This is the only extra round. After it the freeze follows, whatever it shows. The first result stays in results/raw/tuning. Exact wording: docs/DECISIONS.md, 2026-12-28.
