date | phase | decision | reason
2026-12-19 | 0a | Error Prone pinned to 2.48.0 | NullAway 0.12.15 fails with Error Prone 2.49+ (NoClassDefFoundError DescendantOf); 2.48.0 is the newest that works on JDK 25
2026-12-19 | 0a | google-java-format 2.0.0 instead of 1.37.0 | 1.37.0 fails inside Spotless on JDK 25 (InvocationTargetException); 2.0.0 works
2026-12-19 | 0a | JUnit 5.13.4, Logback 1.5.38, Flyway 11.20.3, NullAway 0.12.15 kept on the plan's series | Newer majors exist (JUnit 6, Logback 1.6, Flyway 13, NullAway 0.14) but the plan names these series
2026-12-19 | 0a | Testcontainers 2.0.5 (artifact testcontainers-postgresql) | Latest stable; 2.x renamed the postgresql module artifact
2026-12-19 | 0a | Wrapper generated from a downloaded Gradle 9.9.4 with checksum verified | No gradle on the machine
2026-12-21 | 0b | Frontend is lean React + TypeScript + Tailwind (Vite) | owner decision (OQ1); +2.0 h, buffer 4.0 h
2026-12-21 | 0b | TypeScript 6.0.3 instead of 7.1.2 | typescript-eslint 8.76.0 supports TypeScript <6.1.0 only; the Vite template's 7.x would break lint
2026-12-21 | 0b | web/ lint is ESLint (typescript-eslint, react-hooks), not the template's oxlint | owner spec; oxlint is not in the allowed library list
