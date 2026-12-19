# State

Current phase: 0a done. Next: 0b (make targets, Docker Compose, etc.).

## Built in 0a (R59, R83)
- Gradle 9.9.4 wrapper, version catalog, root build script; modules core, ct, app, bench.
- Error Prone + NullAway (ERROR), -Werror, Spotless (google-java-format).
- Test tasks `test` / `stressTest` / `fuzzTest`, wired into `check`.
- CLI `firstcert version|selfcheck`; `Config.fromEnv`; JSON logback config.
- Spike tests: jqwik, hankcs Aho-Corasick, Jazzer resolution.
- CI workflow with secret scan; docs and agent files.

## Open issues
- `version` prints `dev` when run from classes (`:app:run`); the jar manifest carries 0.1.0.
- bench has no sources or JMH plugin yet (phase 8).
- No Makefile yet (phase 0b).
