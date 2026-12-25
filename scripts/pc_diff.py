#!/usr/bin/env python3
"""Regenerates baselines/phishing-catcher from the original phishing_catcher.

    python3 scripts/pc_diff.py

Clones the original at a pinned commit, installs its own requirements into a venv, and writes
  rules.json            its keyword, TLD and confusable tables
  suffixes.dat          the public suffix list inside the pinned `tld` package
  LICENSE               its licence text
  expected_scores.csv   its score_domain() for 1,000 domains: 500 names from the fixture tiles and
                        500 phishunt hosts from the public data branch
  expected_edges.csv    its score_domain() for EDGES below; no score where it raises UnicodeError
  expected_scores.source.json   where all of this came from
The Java port is compared with these files by PcDiffTest. The same inputs give the same bytes.

The original runs on Python 3.8: its pinned python_Levenshtein 0.12.0 does not compile on 3.12,
and since 3.12 sum() rounds differently, which could change the entropy term.
Needs git and uv (which downloads Python 3.8). Domains are read, never contacted.
"""

import csv
import io
import json
import random
import shutil
import subprocess
import sys
from pathlib import Path

REPO = "https://github.com/x0rz/phishing_catcher"
COMMIT = "089208e3b8f052d494767c066866e80869add0cf"
DATA_COMMIT = "028dc15ec350e7e90b655dce91093537fadf97ea"  # of the public data branch
PYTHON = "3.8"
SEED = 42
PER_SOURCE = 500

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "baselines" / "phishing-catcher"
WORK = ROOT / "build" / "tmp" / "pc_diff"
TILES = ROOT / "ct/src/test/resources/tiles/sycamore2027h1/tile/data"

# Branches that 1,000 real names may not reach.
EDGES = [
    # Inner TLD, first word, nesting
    "paypal.com.domain.com", "com-account-management.info", "com.example.ga", "net.example.org",
    "www.paypal.com.security.accountupdate.gq", "a.b.c.d.e.f.example.com", "example.com", "com",
    # Hyphens, punycode anywhere switches the hyphen penalty off
    "www.paypal-datacenter.com-acccount-alert.com", "a-b-c-d.com", "a-b-c-d-e.com",
    "www.xn--a-b-c-d-e-f.com", "x.gov-login.com", "cgi-bin.impots.gouv.fr",
    # One edit from a strong keyword, several times, and the generic words
    "paypol.com", "paypa.com", "paypall.com", "paypal.com", "paypol-paypol.netflx.com",
    "gmai.com", "email.com", "mail.example.com", "cloud.gmal.com", "gmail-gmial.com",
    # Punycode is decoded and unconfused only at the very start of what is left without the TLD
    "xn--pypal-4ve.login.com", "xn--pypal-4ve.com", "www.xn--pypal-4ve.com", "xn--ls8h.login.la",
    "xn--80ak6aa92e.secure.com", "xn--80ak6aa92e.xn--p1ai", "xn--pypal-4ve.a-b-c-d-e.com",
    # The original raises UnicodeError: no round trip, bad punycode, a label over 63 characters
    "xn--strae-oqa.login.de", "xn--a.login.com", "xn--pypal-4ve." + "a" * 64 + ".com",
    # Entropy 1.75, 2.25 and 2.75: times ten, Python rounds the half to even (18, 22, 28)
    "aaaabbcd", "aabbccde", "aabcdefg", "aaaa", "ab",
    # Suffix rules of the pinned tld package: wildcard, exception, private, unknown, trailing dot
    "shop.example.ck", "www.ck", "a.www.ck", "a.b.kobe.jp", "city.kobe.jp", "x.city.kobe.jp",
    "login.github.io", "a.b.compute.amazonaws.com", "example.co.uk", "login.pages.dev",
    "verify.web.app", "foo.invalidtld", "example.com.", "*.example.com", "*.com", "*.*.example.com",
    "*.support", "pay_pal.com", "login.account.security.update.online", "",
    # Not ASCII: cannot come from a certificate, but the port should agree anyway
    "p\u0430ypal.com", "\u24df\u0430ypal.com", "\U0001d429aypal.com", "caf\u00e9-paypal.com",
]


def run(*args, **kwargs):
    return subprocess.run([str(a) for a in args], check=True, capture_output=True, **kwargs).stdout


def fetch_original() -> Path:
    src = WORK / "phishing_catcher"
    if not src.is_dir():
        run("git", "clone", "-q", REPO, src)
    run("git", "-C", src, "checkout", "-q", "--force", COMMIT)
    return src


def make_venv(src: Path) -> Path:
    venv = WORK / "venv"
    python = venv / "bin" / "python"
    if not python.exists():
        run("uv", "venv", "-q", "--python", PYTHON, venv)
    run("uv", "pip", "install", "-q", "--python", python, "-r", src / "requirements.txt")
    return python


def der(data: bytes, at: int):
    """Tag, start and end of the content of the DER element at `at`."""
    tag, length, at = data[at], data[at + 1], at + 2
    if length & 0x80:
        count = length & 0x7F
        length, at = int.from_bytes(data[at : at + count], "big"), at + count
    return tag, at, at + length


def san_names(cert: bytes):
    """The dNSName entries of a certificate's subjectAltName extension, wildcards included."""
    at = cert.find(b"\x06\x03\x55\x1d\x11")
    if at < 0:
        return
    tag, start, end = der(cert, at + 5)
    if tag == 0x01:  # critical
        tag, start, end = der(cert, end)
    _, at, end = der(cert, start)
    while at < end:
        tag, start, at = der(cert, at)
        if tag == 0x82:
            yield cert[start:at].decode("ascii")


def tile_certificates(tile: bytes):
    """The certificate or TBSCertificate of every TileLeaf (static-ct-api) of a data tile."""
    at = 0

    def take(length: int) -> bytes:
        nonlocal at
        at += length
        return tile[at - length : at]

    def vector(prefix: int) -> bytes:
        return take(int.from_bytes(take(prefix), "big"))

    while at < len(tile):
        take(8)
        precert = int.from_bytes(take(2), "big") == 1
        if precert:
            take(32)
        yield vector(3)
        vector(2)
        if precert:
            vector(3)
        vector(2)


def fixture_names() -> list:
    names = set()
    for path in sorted(p for p in TILES.rglob("*") if p.is_file()):
        for cert in tile_certificates(path.read_bytes()):
            names.update(n.lower() for n in san_names(cert))
    return sorted(names)


def phishunt_hosts() -> list:
    git = ("git", "-C", ROOT)
    files = run(*git, "ls-tree", "-r", "--name-only", DATA_COMMIT, "data/phishunt/", text=True)
    hosts = set()
    for path in files.split():
        text = run(*git, "show", f"{DATA_COMMIT}:{path}", text=True)
        hosts.update(row["host"].lower() for row in csv.DictReader(io.StringIO(text)))
    return sorted(hosts)


def sample() -> list:
    """500 fixture names, then 500 phishunt hosts that are not among them."""
    rng = random.Random(SEED)
    fixtures = rng.sample(fixture_names(), PER_SOURCE)
    hosts = rng.sample(sorted(set(phishunt_hosts()) - set(fixtures)), PER_SOURCE)
    return fixtures + hosts


def original_scores(src: str):
    """Runs inside the venv: tables and scores of the unmodified original, as JSON."""
    sys.path.insert(0, src)
    import catch_phishing
    import tld
    import yaml
    from confusables import confusables

    # What the original does under `if __name__ == '__main__'`.
    with open(catch_phishing.suspicious_yaml) as f:
        rules = yaml.safe_load(f)
    with open(catch_phishing.external_yaml) as f:
        external = yaml.safe_load(f)
    if external["override_suspicious.yaml"] is True:
        rules = external
    else:
        for table in ("keywords", "tlds"):
            if external[table] is not None:
                rules[table].update(external[table])
    catch_phishing.suspicious = rules

    def score(domain):
        try:
            return catch_phishing.score_domain(domain)
        except UnicodeError:
            return None

    json.dump(
        {
            "keywords": rules["keywords"],
            "tlds": list(rules["tlds"]),
            "confusables": confusables,
            "suffixes": str(Path(tld.__file__).parent / "res/effective_tld_names.dat.txt"),
            "scores": [score(d) for d in json.load(sys.stdin)],
        },
        sys.stdout,
    )


def write_json(path: Path, value) -> None:
    path.write_text(json.dumps(value, indent=1) + "\n", encoding="utf-8")


def write_scores(path: Path, domains: list, scores: list) -> None:
    with path.open("w", encoding="utf-8", newline="") as f:
        out = csv.writer(f, lineterminator="\n")
        out.writerow(["domain", "score"])
        out.writerows(zip(domains, scores))


def main() -> None:
    WORK.mkdir(parents=True, exist_ok=True)
    src = fetch_original()
    python = make_venv(src)
    domains = sample()
    result = json.loads(
        run(python, "-I", __file__, "--score", src, input=json.dumps(domains + EDGES).encode())
    )
    if None in result["scores"][: len(domains)]:
        raise SystemExit("the original raises an error for a sampled domain")
    packages = run("uv", "pip", "freeze", "--python", python, text=True).split()
    version = run(python, "-c", "import platform; print(platform.python_version())", text=True)

    OUT.mkdir(parents=True, exist_ok=True)
    header = {
        "source": REPO,
        "commit": COMMIT,
        "files": ["suspicious.yaml", "external.yaml", "confusables.py"],
        "copyright": "Copyright (c) 2017 @x0rz",
        "licence": "GPL-3.0-only, see LICENSE",
        "note": "Converted by scripts/pc_diff.py; values unchanged.",
    }
    tables = {k: result[k] for k in ("keywords", "tlds", "confusables")}
    write_json(OUT / "rules.json", {"header": header, **tables})
    shutil.copyfile(src / "LICENSE", OUT / "LICENSE")
    shutil.copyfile(result["suffixes"], OUT / "suffixes.dat")
    write_scores(OUT / "expected_scores.csv", domains, result["scores"][: len(domains)])
    write_scores(OUT / "expected_edges.csv", EDGES, result["scores"][len(domains) :])
    write_json(
        OUT / "expected_scores.source.json",
        {
            "generated_by": "scripts/pc_diff.py",
            "original": {"source": REPO, "commit": COMMIT},
            "python": version.strip(),
            "packages": packages,
            "seed": SEED,
            "fixture_names": PER_SOURCE,
            "phishunt_hosts": PER_SOURCE,
            "phishunt_data_commit": DATA_COMMIT,
        },
    )
    print(f"{len(domains)} domains and {len(EDGES)} edge cases scored; wrote {OUT.relative_to(ROOT)}")


if __name__ == "__main__":
    if sys.argv[1:2] == ["--score"]:
        original_scores(sys.argv[2])
    else:
        main()
