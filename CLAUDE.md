@docs/AGENT_CONTEXT.md

# FirstCert

Before any change, read docs/AGENT_CONTEXT.md and docs/STATE.md; update docs/STATE.md when you finish.

## Hard rules

- Fixed stack: never add or swap technologies.
- No Spring. Root package is `firstcert`.
- Never mock the index, the oracle, the baselines or PostgreSQL.
- Never write secrets to files, commits or output.
- GHCR image names are lowercase (ghcr.io/nirmalraj142007-byte/firstcert).
- Every results file carries env, git_sha, run_id.
- After phase 11, never change core/src/main, config/ or data/watchlist/ (frozen at tag frozen-v1).
- Append to docs/DECISIONS.md, never rewrite it.
- Every phase ends with ./gradlew build, make fuzz-short, make stress, make ui-check, make up/down (make targets exist from phase 0b), a commit, and a plain-language explanation.

Details belong in docs/AGENT_CONTEXT.md, not here.
