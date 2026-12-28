# Pre-registered predictions (committed 2026-12-21, before any measurement)

- Index: >= 50k names/s per core at 200k brands for exact + typo paths; approximate path p50 <= 40 us per name; naive <= 200 names/s.
- Memory: compact index <= 200 MB at 200k brands vs >= 600 MB for HashMap<String,int[]>.
- Recall at >= 6 h, K = 500: FirstCert 20-40%; phishing_catcher 5-15%; + top-500 10-25%; dnstwist <= 5%; null ~ 0.
- Replay: ~10k entries/s per t4g.small, network-bound; 4 workers >= 3.3x one.
- Node kill: recovery <= 15 s; 0 lost, 0 duplicated.
- Embarrassing: FirstCert under 1.5x phishing_catcher + top-500; more than 5,000 alerts/day with under 5% precision at K; under 2x at 4 workers; N under 100.
- Amendments: (none yet; the evaluation-set rule is added on day 13, before the window opens).
- Amendment 2026-12-28: evaluation rules as in docs/eval_rules.md, committed before the window opens.
