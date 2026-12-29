#!/usr/bin/env python3
"""Polls public phishing feeds into CSV files for the `data` branch (R21, R22).

Only derived fields are stored: the host, the SHA-256 of the URL, timestamps and, from
phishunt, the company name. Full URLs are never written or printed. The only page content
is the page title that PhishStats gives; it goes to the private store and is never printed.

There are two stores with the same layout. The public one is the `data` branch of this
repository: rows of sources whose licence allows republishing, cron.csv and the row counts
of every source. The private one is another repository: rows of the restricted sources and
everything from Safe Browsing. Without it, those are not requested. Hosts are never printed.

Once a day the new domains of github.com/hagezi/nrd are added to the private store, as hashes.

A row is written once: a (source, host, url_sha256) already in an earlier CSV is skipped.
Sources, terms and time resolution: docs/feeds.md.

Usage: poll_feeds.py --out DIR [--private-out DIR]   (checkouts of the two stores)
       poll_feeds.py --dry-run                     (writes into build/poll-dry-run/)
"""

import argparse
import csv
import gzip
import hashlib
import json
import os
import shutil
import struct
import sys
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable, Iterator
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path

USER_AGENT = "FirstCert-poller (+https://github.com/nirmalraj142007-byte/FirstCert)"
# The minutes of the workflow's cron expression (.github/workflows/poller.yml).
SLOT_MINUTES = (7, 22, 37, 52)
SLOT_SECONDS = 900
# The Safe Browsing sample takes only hosts first listed from here on.
WINDOW_OPEN = datetime(2027, 1, 1, tzinfo=timezone.utc)
SAMPLE_SIZE = 200
SAMPLE_PER_1000 = 25
CHECK_AGE = timedelta(hours=48)
SAFE_BROWSING_URL = "https://safebrowsing.googleapis.com/v4/threatMatches:find"
# Google's own test page, which is always listed: proves that the key works.
SAFE_BROWSING_TEST_URL = "http://testsafebrowsing.appspot.com/s/phishing.html"
SAFE_BROWSING_BATCH = 500
MAX_BYTES = 200 * 1024 * 1024
TIMEOUT_SECONDS = 60
# PhishStats titles are wanted from 14 December 2026 on. A day has 150 requests; the polls need
# at most 80.
TITLES_AFTER = "2026-12-13T23:59:59Z"
TITLE_REQUESTS_PER_DAY = 60
MAX_TITLE = 500
# Newly registered domains of the last 7 days, renewed daily. Collected for a later version only:
# no detector and no rule of the evaluation uses them (docs/DECISIONS.md, amendment 5).
NEW_DOMAINS_URL = "https://raw.githubusercontent.com/hagezi/nrd/main/domains/nrd7.txt"
NEW_DOMAINS_MAGIC = b"FCNRD001"
PHISHUNT_FLAGS = (
    "malicious_google",
    "malicious_openphish",
    "malicious_phishtank",
    "malicious_tweetfeed",
    "malicious_urlscan",
)

ROW_COLUMNS = [
    "host",
    "url_sha256",
    "first_seen",
    "polled_at",
    "scheduled_at",
    "ct_only",
    "company",
    "source_version",
]
POLL_COLUMNS = [
    "scheduled_at",
    "polled_at",
    "source",
    "status",
    "rows_feed",
    "rows_new",
    "backfill",
    "resolution_s",
]
CRON_COLUMNS = ["scheduled_at", "started_at", "delay_s", "trigger", "missed_slots"]
TITLE_COLUMNS = ["host", "url_sha256", "first_seen", "title", "polled_at"]
SAMPLE_COLUMNS = ["host", "first_listed", "sampled_at"]
CHECK_COLUMNS = ["host", "checked_at", "listed"]


@dataclass(frozen=True)
class Entry:
    """One feed entry. The URL stays in memory only."""

    url: str
    first_seen: str = ""
    ct_only: str = ""
    company: str = ""
    title: str = ""


class FormatError(Exception):
    """The download is not the feed it should be."""


class Moved(Exception):
    """A redirect to an address the source is not known to use."""

    def __init__(self, code: int, location: str):
        super().__init__(code)
        self.code = code
        self.location = location


def format_time(t: datetime) -> str:
    return t.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def parse_time(text: object) -> datetime | None:
    """An ISO 8601 time; a time without a zone is UTC."""
    if not isinstance(text, str):
        return None
    try:
        t = datetime.fromisoformat(text.strip())
        return t.replace(tzinfo=timezone.utc) if t.tzinfo is None else t.astimezone(timezone.utc)
    except (ValueError, OverflowError):
        return None


def timestamp(text: object) -> str:
    t = parse_time(text)
    return "" if t is None else format_time(t)


def parse_json_list(body: bytes) -> list:
    try:
        items = json.loads(body)
    except ValueError as e:
        raise FormatError from e
    if not isinstance(items, list):
        raise FormatError
    return items


def parse_phishstats(body: bytes) -> Iterator[Entry]:
    """One page of the API: a JSON list. Yields one entry per item, to show how full it was."""
    for item in parse_json_list(body):
        url = item.get("url") if isinstance(item, dict) else None
        seen = item.get("date") if isinstance(item, dict) else None
        title = item.get("title") if isinstance(item, dict) else None
        yield Entry(
            url if isinstance(url, str) else "",
            timestamp(seen),
            title=" ".join(title.split())[:MAX_TITLE] if isinstance(title, str) else "",
        )


def parse_phishunt(body: bytes) -> Iterator[Entry]:
    for item in parse_json_list(body):
        if not isinstance(item, dict) or not isinstance(item.get("url"), str):
            continue
        ct_only = not any(item.get(flag) is True for flag in PHISHUNT_FLAGS)
        company = item.get("company")
        yield Entry(
            item["url"],
            timestamp(item.get("first_seen")),
            "true" if ct_only else "false",
            company if isinstance(company, str) else "",
        )


def parse_openphish(body: bytes) -> Iterator[Entry]:
    """One URL per line, without a time."""
    for line in body.decode("utf-8", "replace").splitlines():
        if line.startswith(("http://", "https://")):
            yield Entry(line)


def parse_phishtank(body: bytes) -> Iterator[Entry]:
    reader = csv.DictReader(body.decode("utf-8", "replace").splitlines(keepends=True))
    if not {"url", "submission_time"} <= set(reader.fieldnames or ()):
        raise FormatError
    for row in reader:
        if row["url"]:
            yield Entry(row["url"], timestamp(row["submission_time"]))


def parse_certpl(body: bytes) -> Iterator[Entry]:
    """Domains, not URLs. The oldest entry first: a domain can come back after 6 months."""
    entries = []
    for item in parse_json_list(body):
        domain = item.get("DomainAddress") if isinstance(item, dict) else None
        if isinstance(domain, str):
            entries.append(Entry(f"http://{domain}/", timestamp(item.get("InsertDate"))))
    # An entry without a readable time comes last: the time of another one is worth more.
    yield from sorted(entries, key=lambda e: e.first_seen or "9999")


@dataclass(frozen=True)
class Source:
    name: str
    url: str
    parse: Callable[[bytes], Iterator[Entry]]
    # How often the publisher updates the feed; None when unknown.
    resolution_s: int | None
    # Whether the licence allows republishing; otherwise rows go to the private store only.
    public: bool = False
    # Least time between two requests, counted in cron slots.
    min_interval_s: int = 0
    # Prefixes the server may redirect to. Any other redirect is reported, not followed.
    redirects: tuple[str, ...] = ()
    # An API: the environment variable with its key, and how to page through it.
    key_env: str = ""
    max_pages: int = 1
    page_size: int = 0
    # Where to ask for older entries, oldest first, whose titles are not stored yet.
    titles_url: str = ""
    # Whether its hosts can enter the Safe Browsing sample.
    sampled: bool = True


SOURCES = (
    Source(
        "phishstats",
        "https://api.phishstats.info/api/phishing?_sort=-date&_size=100",
        parse_phishstats,
        # Its data is refreshed every 90 minutes.
        5400,
        # At most 16 polls of 5 pages a day: 80 requests, of the 150 a free key allows.
        min_interval_s=5400,
        key_env="PHISHSTATS_KEY",
        max_pages=5,
        page_size=100,
        titles_url="https://api.phishstats.info/api/phishing"
        "?_sort=date&_size=100&_where=(date,gt,{after})",
    ),
    Source("phishunt", "https://phishunt.io/feed.json", parse_phishunt, 3600, public=True),
    Source(
        "openphish",
        "https://openphish.com/feed.txt",
        parse_openphish,
        43200,
        redirects=("https://raw.githubusercontent.com/openphish/public_feed/",),
    ),
    Source(
        "phishtank",
        "http://data.phishtank.com/data/online-valid.csv",
        parse_phishtank,
        3600,
        # Without an application key PhishTank allows 75 downloads in 3 days.
        min_interval_s=3600,
        redirects=("https://data.phishtank.com/", "https://cdn.phishtank.com/"),
    ),
    # CERT Polska's Warning List. Many more hosts than the others, and for Polish users.
    Source(
        "certpl",
        "https://hole.cert.pl/domains/v2/domains.json",
        parse_certpl,
        300,
        public=True,
        sampled=False,
    ),
)


class _Redirects(urllib.request.HTTPRedirectHandler):
    def __init__(self, allowed: tuple[str, ...]):
        self.allowed = allowed

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not newurl.startswith(self.allowed):
            raise Moved(code, newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def open_url(request: urllib.request.Request, redirects: tuple[str, ...]):
    # With no allowed prefix, startswith(()) is false: every redirect raises.
    opener = urllib.request.build_opener(_Redirects(redirects))
    return opener.open(request, timeout=TIMEOUT_SECONDS)


def download(source: Source, url: str, state: dict, extra: dict) -> tuple[str, bytes, dict]:
    """(status, body, validators). The status is ok, not_modified or why it failed."""
    headers = {"User-Agent": USER_AGENT} | extra
    if state.get("etag"):
        headers["If-None-Match"] = state["etag"]
    if state.get("last_modified"):
        headers["If-Modified-Since"] = state["last_modified"]
    try:
        request = urllib.request.Request(url, headers=headers)
        with open_url(request, source.redirects) as response:
            body = response.read(MAX_BYTES + 1)
            if len(body) > MAX_BYTES:
                return "too_large", b"", {}
            validators = {
                "etag": response.headers.get("ETag"),
                "last_modified": response.headers.get("Last-Modified"),
            }
            return "ok", body, {k: v for k, v in validators.items() if v}
    except Moved as e:
        where = e.location.split("?")[0]
        warn(f"{source.name}: the feed has moved (HTTP {e.code}) to {where}; not followed")
        return f"moved_{e.code}", b"", {}
    except urllib.error.HTTPError as e:
        e.close()
        return ("not_modified" if e.code == 304 else f"http_{e.code}"), b"", {}
    except Exception as e:  # Network and protocol errors: record, go on with the other feeds.
        reason = getattr(e, "reason", e)
        return f"error_{type(reason).__name__}", b"", {}


def host_of(url: str) -> str | None:
    """The host of a URL in lowercase ASCII, or None."""
    try:
        host = urllib.parse.urlsplit(url).hostname
        if not host:
            return None
        host = host.rstrip(".").lower()
        if not host.isascii():
            host = host.encode("idna").decode("ascii")
    except (ValueError, UnicodeError):
        return None
    if not host or len(host) > 253:
        return None
    return host if all(c.isalnum() or c in "-._:" for c in host) else None


def read_csv(path: Path) -> list[dict[str, str]]:
    if not path.exists():
        return []
    with path.open(newline="", encoding="utf-8") as f:
        return list(csv.DictReader(f))


def append_csv(path: Path, columns: list[str], rows: list[dict]) -> None:
    """Appends rows; writes the header into a new file. Never overwrites."""
    if not rows:
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    new = not path.exists()
    with path.open("a", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, columns, lineterminator="\n")
        if new:
            writer.writeheader()
        writer.writerows(rows)


@dataclass
class History:
    """What the earlier CSVs hold."""

    seen: dict[str, set[tuple[str, str]]]
    # Per host of a sampled source, the earliest listing; None when it may be older than anything known.
    listed: dict[str, datetime | None]

    def add(self, source: Source, row: dict[str, str], backfill: bool) -> None:
        self.seen.setdefault(source.name, set()).add((row["host"], row["url_sha256"]))
        if not source.sampled:
            return
        at = parse_time(row["first_seen"])
        if at is None and not backfill:
            # New since the previous poll, so listed about now.
            at = parse_time(row["polled_at"])
        host = row["host"]
        if at is None:
            self.listed[host] = None
        elif host not in self.listed:
            self.listed[host] = at
        elif (known := self.listed[host]) is not None:
            self.listed[host] = min(known, at)


def read_history(public: Path, private: Path | None) -> History:
    history = History({}, {})
    for source in SOURCES:
        data = public if source.public else private
        if data is None:
            continue
        backfills = {
            row["polled_at"]
            for row in read_csv(data / "polls.csv")
            if row["source"] == source.name and row["backfill"] == "true"
        }
        for path in sorted((data / source.name).glob("*/*.csv")):
            for row in read_csv(path):
                history.add(source, row, row["polled_at"] in backfills)
    return history


def read_state(data: Path) -> dict:
    path = data / "state.json"
    return json.loads(path.read_text()) if path.exists() else {}


def write_state(data: Path, state: dict) -> None:
    (data / "state.json").write_text(json.dumps(state, indent=2, sort_keys=True) + "\n")


def poll_line(source: str, now: datetime, slot: datetime, status: str = "") -> dict:
    return {
        "scheduled_at": format_time(slot),
        "polled_at": format_time(now),
        "source": source,
        "status": status,
        "rows_feed": "",
        "rows_new": 0,
        "backfill": "false",
        "resolution_s": "",
    }


def url_digest(url: str) -> str:
    return hashlib.sha256(url.encode("utf-8", "replace")).hexdigest()


def fetch(source: Source, own: dict, key: str, seen: set) -> tuple[str, list[Entry], str, dict]:
    """(status, entries, version of the feed, validators for the next request)."""
    if source.max_pages == 1:
        status, body, validators = download(source, source.url, own, {})
        if status != "ok":
            return status, [], "", {}
        entries = list(source.parse(body))
        version = (
            validators.get("etag")
            or validators.get("last_modified")
            or "sha256:" + hashlib.sha256(body).hexdigest()[:16]
        )
        return status, entries, version, validators

    # Newest first: read pages until one holds nothing new or is not full.
    entries: list[Entry] = []
    digest = hashlib.sha256()
    status = "ok"
    for page in range(source.max_pages):
        answer, body, _ = download(source, f"{source.url}&_p={page}", {}, {"X-API-Key": key})
        if answer != "ok":
            if page == 0:
                return answer, [], "", {}
            status = f"partial_{answer}"
            break
        digest.update(body)
        items = list(source.parse(body))
        entries += items
        new = any((host_of(e.url), url_digest(e.url)) not in seen for e in items if host_of(e.url))
        if len(items) < source.page_size or not new:
            break
    else:
        # Everything up to the last page was new: older new entries may be beyond it.
        if seen:
            status = "ok_page_cap"
    return status, entries, "sha256:" + digest.hexdigest()[:16], {}


class Titles:
    """The page titles of one source, in the private store. An empty title is stored too."""

    def __init__(self, source: Source, data: Path, now: datetime, slot: datetime):
        self.directory = data / f"{source.name}_titles"
        self.file = self.directory / f"{slot:%Y-%m-%d}" / f"{slot:%H%M}.csv"
        self.polled_at = format_time(now)
        self.seen = {
            (row["host"], row["url_sha256"])
            for path in self.directory.glob("*/*.csv")
            for row in read_csv(path)
        }

    def add(self, entries: list[Entry]) -> int:
        """Writes the titles that are new, and returns their number."""
        rows = []
        for entry in entries:
            key = (host_of(entry.url), url_digest(entry.url))
            if key[0] is None or key in self.seen:
                continue
            self.seen.add(key)
            rows.append(
                {
                    "host": key[0],
                    "url_sha256": key[1],
                    "first_seen": entry.first_seen,
                    "title": entry.title,
                    "polled_at": self.polled_at,
                }
            )
        append_csv(self.file, TITLE_COLUMNS, rows)
        return len(rows)


def fetch_older_titles(
    source: Source, titles: Titles, state: dict, key: str, now: datetime, slot: datetime
) -> dict | None:
    """Goes through the entries since TITLES_AFTER once, over several runs if needed.

    Returns a line of polls.csv, or None if there is nothing left to do.
    """
    own = state.setdefault(titles.directory.name, {"after": TITLES_AFTER})
    if own.get("done"):
        return None
    line = poll_line(titles.directory.name, now, slot) | {"backfill": "true"}
    if not key:
        return line | {"status": "no_key"}
    today = f"{now:%Y-%m-%d}"
    if own.get("day") != today:
        own |= {"day": today, "requests": 0}
    status, fetched, new = "partial_daily_limit", 0, 0
    while own["requests"] < TITLE_REQUESTS_PER_DAY:
        own["requests"] += 1
        url = source.titles_url.format(after=own["after"])
        answer, body, _ = download(source, url, {}, {"X-API-Key": key})
        if answer != "ok":
            status = answer
            break
        try:
            entries = list(source.parse(body))
        except FormatError:
            status = "bad_format"
            break
        fetched += len(entries)
        new += titles.add(entries)
        if len(entries) < source.page_size:
            own["done"] = True
            status = "ok"
            break
        last = parse_time(max(e.first_seen for e in entries))
        if last is None:
            status = "bad_format"
            break
        # The next page repeats the last second, which may not have been complete.
        again = format_time(last - timedelta(seconds=1))
        own["after"] = again if again > own["after"] else format_time(last)
    return line | {"status": status, "rows_feed": fetched, "rows_new": new}


def new_domain_files(data: Path) -> list[Path]:
    return sorted((data / "nrd").glob("*/*.bin.gz"))


def read_new_domains(path: Path) -> tuple[datetime, set[bytes]]:
    """(fetch time, first 8 bytes of the SHA-256 of every domain) of one file."""
    body = gzip.decompress(path.read_bytes())
    seconds, count = struct.unpack_from(">QI", body, len(NEW_DOMAINS_MAGIC))
    start = len(NEW_DOMAINS_MAGIC) + 12
    if not body.startswith(NEW_DOMAINS_MAGIC) or len(body) != start + 8 * count:
        raise FormatError
    hashes = {body[i : i + 8] for i in range(start, len(body), 8)}
    return datetime.fromtimestamp(seconds, timezone.utc), hashes


def write_new_domains(path: Path, fetched_at: datetime, hashes: set[bytes]) -> None:
    """Magic, fetch time in seconds (8 bytes), number (4 bytes), the hashes in ascending order."""
    head = NEW_DOMAINS_MAGIC + struct.pack(">QI", int(fetched_at.timestamp()), len(hashes))
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(gzip.compress(head + b"".join(sorted(hashes)), mtime=0))


def poll_new_domains(data: Path, state: dict, now: datetime, slot: datetime, url: str) -> dict:
    """Stores the domains that no earlier fetch had; once a day. `data` is private."""
    line = poll_line("nrd", now, slot) | {"resolution_s": 86400}
    own = state.setdefault("nrd", {})
    today = f"{now:%Y-%m-%d}"
    if own.get("fetched_on") == today:
        return line | {"status": "skipped_interval"}
    source = Source("nrd", url, lambda body: iter(()), 86400)
    status, body, _ = download(source, url, {}, {})
    if status != "ok":
        return line | {"status": status}  # the next run tries again
    hashes = {
        hashlib.sha256(name).digest()[:8]
        for name in (raw.strip().lower() for raw in body.splitlines())
        if name and not name.startswith(b"#") and b"." in name
    }
    if not hashes:
        return line | {"status": "no_rows", "rows_feed": 0}
    earlier = new_domain_files(data)
    found = len(hashes)
    for path in earlier:
        hashes -= read_new_domains(path)[1]
    if hashes:
        write_new_domains(data / "nrd" / f"{slot:%Y-%m-%d}" / f"{slot:%H%M}.bin.gz", now, hashes)
    own["fetched_on"] = today
    return line | {
        "status": "ok",
        "rows_feed": found,
        "rows_new": len(hashes),
        "backfill": "false" if earlier else "true",
    }


def poll(
    source: Source,
    data: Path,
    state: dict,
    key: str,
    history: History,
    now: datetime,
    slot: datetime,
    titles: Titles | None = None,
) -> dict:
    """Polls one source, writes its new rows and returns its line of polls.csv."""
    line = poll_line(source.name, now, slot) | {"resolution_s": source.resolution_s or ""}
    if source.key_env and not key:
        return line | {"status": "no_key"}
    own = state.setdefault(source.name, {})
    last = parse_time(own.get("last_request"))
    if last is not None and (slot - last).total_seconds() < source.min_interval_s:
        return line | {"status": "skipped_interval"}
    own["last_request"] = format_time(slot)

    seen = history.seen.setdefault(source.name, set())
    backfill = not seen
    try:
        status, entries, version, validators = fetch(source, own, key, seen)
    except (FormatError, csv.Error):
        return line | {"status": "bad_format"}
    if status != "ok" and not entries:
        return line | {"status": status}

    if titles is not None:
        titles.add(entries)
    usable = 0
    rows = []
    for entry in entries:
        host = host_of(entry.url)
        if host is None:
            continue
        usable += 1
        digest = url_digest(entry.url)
        if (host, digest) in seen:
            continue
        row = {
            "host": host,
            "url_sha256": digest,
            "first_seen": entry.first_seen,
            "polled_at": line["polled_at"],
            "scheduled_at": line["scheduled_at"],
            "ct_only": entry.ct_only,
            "company": entry.company,
            "source_version": version,
        }
        rows.append(row)
        history.add(source, row, backfill)
    if not usable:
        # Keep the old validators, so that the next run downloads again.
        return line | {"status": "no_rows", "rows_feed": 0}

    name = f"{slot:%Y-%m-%d}/{slot:%H%M}.csv"
    append_csv(data / source.name / name, ROW_COLUMNS, rows)
    own.pop("etag", None)
    own.pop("last_modified", None)
    own.update(validators)
    return line | {
        "status": status,
        "rows_feed": usable,
        "rows_new": len(rows),
        "backfill": "true" if backfill and rows else "false",
    }


def in_sample(host: str) -> bool:
    return int(hashlib.sha256(host.encode()).hexdigest()[:8], 16) % 1000 < SAMPLE_PER_1000


def extend_sample(data: Path, history: History, now: datetime) -> list[dict[str, str]]:
    """Adds eligible hosts until the sample is full, and returns the whole sample."""
    path = data / "sb_sample.csv"
    sample = read_csv(path)
    taken = {row["host"] for row in sample}
    eligible = sorted(
        (at, host)
        for host, at in history.listed.items()
        # A time in the future is a feed's mistake, not a listing.
        if at is not None and WINDOW_OPEN <= at <= now + timedelta(hours=1)
        if host not in taken and in_sample(host)
    )
    added = [
        {"host": host, "first_listed": format_time(at), "sampled_at": format_time(now)}
        for at, host in eligible[: max(0, SAMPLE_SIZE - len(sample))]
    ]
    append_csv(path, SAMPLE_COLUMNS, added)
    return sample + added


def lookup(urls: list[str], key: str, endpoint: str) -> set[str]:
    """The URLs Safe Browsing lists. The key travels in a header, never in the URL."""
    body = {
        "client": {"clientId": "firstcert-poller", "clientVersion": "1"},
        "threatInfo": {
            "threatTypes": [
                "MALWARE",
                "SOCIAL_ENGINEERING",
                "UNWANTED_SOFTWARE",
                "POTENTIALLY_HARMFUL_APPLICATION",
            ],
            "platformTypes": ["ANY_PLATFORM"],
            "threatEntryTypes": ["URL"],
            "threatEntries": [{"url": url} for url in urls],
        },
    }
    request = urllib.request.Request(
        endpoint,
        data=json.dumps(body).encode(),
        headers={
            "Content-Type": "application/json",
            "User-Agent": USER_AGENT,
            "X-Goog-Api-Key": key,
        },
    )
    # No redirects: they would carry the key to another address.
    with open_url(request, ()) as response:
        answer = json.loads(response.read(MAX_BYTES))
    return {match["threat"]["url"] for match in answer.get("matches", [])}


def root_url(host: str) -> str:
    return f"http://[{host}]/" if ":" in host else f"http://{host}/"


def check_safe_browsing(
    data: Path, sample: list, key: str, endpoint: str, now: datetime, slot: datetime
) -> dict:
    """Checks the young sampled hosts and returns a line of polls.csv. `data` is private."""
    line = poll_line("safebrowsing", now, slot) | {"rows_feed": 0}
    if not key:
        return line | {"status": "no_key"}
    young = []
    for row in sample:
        at = parse_time(row["first_listed"])
        if at is not None and now - at < CHECK_AGE:
            young.append(row["host"])
    testing = now < WINDOW_OPEN
    urls = [SAFE_BROWSING_TEST_URL] if testing else [root_url(host) for host in young]
    if not urls:
        return line | {"status": "nothing_to_check"}
    matched: set[str] = set()
    try:
        for i in range(0, len(urls), SAFE_BROWSING_BATCH):
            matched |= lookup(urls[i : i + SAFE_BROWSING_BATCH], key, endpoint)
    except urllib.error.HTTPError as e:
        e.close()
        return line | {"status": f"http_{e.code}"}
    except Moved as e:
        return line | {"status": f"moved_{e.code}"}
    except Exception as e:
        # Only the class name: a message can quote a request header, and so the key.
        return line | {"status": f"error_{type(e).__name__}"}
    if not testing:
        append_csv(
            data / "sb_checks.csv",
            CHECK_COLUMNS,
            [
                {
                    "host": host,
                    "checked_at": format_time(now),
                    "listed": "true" if root_url(host) in matched else "false",
                }
                for host in young
            ],
        )
    status = "key_ok" if testing else "ok"
    return line | {"status": status, "rows_feed": len(urls), "rows_new": len(matched)}


def slot_of(t: datetime) -> datetime:
    """The latest cron minute at or before t."""
    base = t.replace(second=0, microsecond=0)
    earlier = [m for m in SLOT_MINUTES if m <= base.minute]
    if earlier:
        return base.replace(minute=max(earlier))
    return base.replace(minute=SLOT_MINUTES[-1]) - timedelta(hours=1)


def record_cron(data: Path, now: datetime, slot: datetime, trigger: str) -> int:
    """Appends to cron.csv and returns the number of slots without a run before this one."""
    path = data / "cron.csv"
    earlier = read_csv(path)
    previous = parse_time(earlier[-1]["scheduled_at"]) if earlier else None
    missed = 0
    if previous is not None:
        missed = max(0, int((slot - previous).total_seconds()) // SLOT_SECONDS - 1)
    append_csv(
        path,
        CRON_COLUMNS,
        [
            {
                "scheduled_at": format_time(slot),
                "started_at": format_time(now),
                "delay_s": int((now - slot).total_seconds()),
                "trigger": trigger,
                "missed_slots": missed,
            }
        ],
    )
    return missed


def warn(message: str) -> None:
    """Shown as an annotation on a GitHub Actions run."""
    print(f"::warning::{message}" if os.environ.get("GITHUB_ACTIONS") else f"warning: {message}")


def run(
    out: Path,
    private_out: Path | None,
    now: datetime,
    keys: dict[str, str],
    trigger: str,
    sources: tuple[Source, ...] = SOURCES,
    safe_browsing_url: str = SAFE_BROWSING_URL,
    new_domains_url: str = NEW_DOMAINS_URL,
) -> list[dict]:
    csv.field_size_limit(10_000_000)
    public = out / "data"
    public.mkdir(parents=True, exist_ok=True)
    private = None
    if private_out is not None:
        private = private_out / "data"
        private.mkdir(parents=True, exist_ok=True)
    slot = slot_of(now)
    missed = record_cron(public, now, slot, trigger)
    if missed:
        warn(f"{missed} scheduled slot(s) without a run before {format_time(slot)}")

    public_state = read_state(public)
    private_state = {} if private is None else read_state(private)
    history = read_history(public, private)
    lines = []
    for source in sources:
        data = public if source.public else private
        if data is None:
            lines.append(poll_line(source.name, now, slot, "skipped_no_private_repo"))
            continue
        state = public_state if source.public else private_state
        key = keys.get(source.key_env, "")
        if not source.titles_url:
            lines.append(poll(source, data, state, key, history, now, slot))
            continue
        titles = Titles(source, data, now, slot)
        lines.append(poll(source, data, state, key, history, now, slot, titles))
        older = fetch_older_titles(source, titles, state, key, now, slot)
        if older is not None:
            lines.append(older)

    if new_domains_url and private is None:
        lines.append(poll_line("nrd", now, slot, "skipped_no_private_repo"))
    elif new_domains_url and private is not None:
        try:
            line = poll_new_domains(private, private_state, now, slot, new_domains_url)
        except Exception as e:  # The evaluation needs the feeds, not this list: never lose them.
            line = poll_line("nrd", now, slot, f"error_{type(e).__name__}")
        lines.append(line)

    if private is None:
        sample = []
        check = poll_line("safebrowsing", now, slot, "skipped_no_private_repo")
    else:
        sample = extend_sample(private, history, now)
        check = check_safe_browsing(
            private, sample, keys.get("SAFEBROWSING_KEY", ""), safe_browsing_url, now, slot
        )
    lines.append(check)

    write_state(public, public_state)
    # How many hosts Safe Browsing lists is a result of its own: it stays private.
    append_csv(public / "polls.csv", POLL_COLUMNS, lines[:-1] + [check | {"rows_new": ""}])
    if private is not None:
        write_state(private, private_state)
        public_names = [s.name for s in sources if s.public]
        append_csv(
            private / "polls.csv",
            POLL_COLUMNS,
            [line for line in lines if line["source"] not in public_names],
        )

    key_names = {s.name: s.key_env for s in sources} | {"safebrowsing": "SAFEBROWSING_KEY"}
    key_names |= {f"{s.name}_titles": s.key_env for s in sources}
    quiet = ("ok", "key_ok", "not_modified", "skipped_interval", "nothing_to_check")
    for line in lines:
        rows_new = "-" if line["source"] == "safebrowsing" else line["rows_new"]
        print(
            f"{line['source']:<18}{line['status']:<25}rows_feed={line['rows_feed']}"
            f" rows_new={rows_new} backfill={line['backfill']}"
        )
        if line["status"] == "no_key":
            warn(f"{line['source']}: {key_names[line['source']]} is not set")
        elif line["status"] not in quiet:
            warn(f"{line['source']}: {line['status']}")
    if private is None:
        warn("no private repository: restricted sources and Safe Browsing were skipped")
    else:
        print(f"sample: {len(sample)} of {SAMPLE_SIZE} hosts")
    return lines


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Poll the phishing feeds into CSV files.")
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--out", type=Path, help="checkout of the public data branch")
    target.add_argument(
        "--dry-run", action="store_true", help="write into build/poll-dry-run/ from scratch"
    )
    parser.add_argument("--private-out", type=Path, help="checkout of the private repository")
    args = parser.parse_args(argv)
    out, private_out = args.out, args.private_out
    if args.dry_run:
        root = Path(__file__).resolve().parent.parent / "build" / "poll-dry-run"
        shutil.rmtree(root, ignore_errors=True)
        out, private_out = root / "public", root / "private"
    keys = {
        name: os.environ.get(name, "").strip() for name in ("PHISHSTATS_KEY", "SAFEBROWSING_KEY")
    }
    try:
        run(
            out,
            private_out,
            datetime.now(timezone.utc).replace(microsecond=0),
            keys,
            os.environ.get("GITHUB_EVENT_NAME", "local"),
        )
    except Exception as e:
        # The log is public and a message can quote a host or a key: class and line only.
        trace = e.__traceback__
        while trace is not None and trace.tb_next is not None:
            trace = trace.tb_next
        where = f"{Path(trace.tb_frame.f_code.co_filename).name}:{trace.tb_lineno}" if trace else ""
        print(f"poll failed: {type(e).__name__} at {where}", file=sys.stderr)
        return 1
    if args.dry_run:
        print(f"dry run: files under {root}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
