# Licence notes

Not legal advice; this records what was checked and why the code is laid out as it is.

| Part | Licence |
|------|---------|
| Everything not named below | Apache-2.0 (`LICENSE`) |
| `baselines/phishing-catcher/` | GPL-3.0-only (`baselines/phishing-catcher/LICENSE`) |
| `baselines/phishing-catcher/suffixes.dat` | MPL-2.0 (the Public Suffix List, notice in the file) |
| `bench` uses JMH | GPL-2.0 with Classpath Exception; not part of the application or the image |

## phishing_catcher

- Source: https://github.com/x0rz/phishing_catcher at `089208e3b8f052d494767c066866e80869add0cf`,
  Copyright (c) 2017 @x0rz. Its file header says "version 3 of the License", without "or later".
- `PhishingCatcherScorer` translates `score_domain` line by line and `rules.json` holds its tables,
  so both are derived works and stay under GPL-3.0-only.
- `PinnedTld` follows `get_tld` of the Python package tld 0.7.9 (MPL 1.1/GPL 2.0/LGPL 2.1 or later).
  The LGPL lets a recipient use the GPL of version 2 or later instead, hence GPL-3.0.
- Apache-2.0 code may be combined into a GPL-3.0 work, but GPL code may not become Apache-2.0.
  So nothing from this folder may be copied into core, ct, app or bench, and it is a Gradle project
  of its own (`:phishing-catcher`) that uses none of them.

- The port has a command line (`:phishing-catcher:installDist`). `scripts/compare_detectors.py` starts it
  as a separate process and reads its output file; no module links to it.

## The Docker image

- In this repository the two parts lie side by side, each under its own licence.
- An image in which the app calls the port is one combined work. Whoever passes it on, for
  example by pushing it to GHCR, must do so under GPL-3.0 as a whole: licence text included and the
  complete source of that image offered (the public repository at the commit in `FC_GIT_SHA`).
  The Apache-2.0 files stay usable under Apache-2.0 on their own.
- **Today's image does not contain the port**: `app` does not depend on `:phishing-catcher`, and
  the runtime stage copies only the app's installation. It is Apache-2.0 plus its libraries.
- When `app` starts to depend on it, the same change must: update this file and the README, copy
  both licence texts into the image, and set the label
  `org.opencontainers.image.licenses=GPL-3.0-only`.
