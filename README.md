# FirstCert

FirstCert finds lookalike phishing domains in public Certificate Transparency logs.

- `make up`: PostgreSQL, a replay of saved log tiles, and the web page on http://localhost:8080
- Alerts are suspicious names, not proven phishing
- `make build`: build and all tests
- `make results`: every summary and chart in `results/`, from the raw outputs in `results/raw/`
- Predictions written down before any measurement: [preregistration.md](preregistration.md)

## Licence

FirstCert is licensed under [Apache-2.0](LICENSE), except for
[baselines/phishing-catcher/](baselines/phishing-catcher/). That folder is a port of
[phishing_catcher](https://github.com/x0rz/phishing_catcher), Copyright (c) 2017 @x0rz, and is
licensed under the [GNU GPL, version 3 only](baselines/phishing-catcher/LICENSE), like the original.

The app calls that port to compare FirstCert with it. So the Docker image and the installed app, which
contain both, are passed on under GPL-3.0 as a whole; their complete source is this repository at the
commit in `FC_GIT_SHA`. The Apache-2.0 files stay usable under Apache-2.0 on their own. Details:
[docs/licences.md](docs/licences.md).
