"""Tests of poll_feeds.py against a real HTTP server on this machine.

Run: python3 -m unittest discover -s scripts
"""

import contextlib
import csv
import dataclasses
import gzip
import hashlib
import io
import json
import tempfile
import threading
import unittest
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import poll_feeds

BEFORE = datetime(2026, 12, 26, 10, 8, tzinfo=timezone.utc)
INSIDE = datetime(2027, 1, 2, 10, 8, tzinfo=timezone.utc)
KEY = "test-key-that-must-not-show"


def sampled_hosts(count, prefix="h"):
    """Hosts that the hash puts into the sample."""
    found, i = [], 0
    while len(found) < count:
        host = f"{prefix}{i}.example"
        if poll_feeds.in_sample(host):
            found.append(host)
        i += 1
    return found


class Feeds(BaseHTTPRequestHandler):
    """Serves server.pages: path -> (status, headers, body). Records every request."""

    def do_GET(self):
        self.answer(b"")

    def do_POST(self):
        self.answer(self.rfile.read(int(self.headers["Content-Length"])))

    def answer(self, sent):
        self.server.requests.append((self.path, dict(self.headers), sent))
        status, headers, body = self.server.pages[self.path]
        if "ETag" in headers and self.headers.get("If-None-Match") == headers["ETag"]:
            status, body = 304, b""
        self.send_response(status)
        for name, value in headers.items():
            self.send_header(name, value)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


class PollerTest(unittest.TestCase):
    def setUp(self):
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Feeds)
        self.server.pages, self.server.requests = {}, []
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        self.base = f"http://127.0.0.1:{self.server.server_port}"
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.out = Path(directory.name) / "public"
        self.private_out = Path(directory.name) / "private"
        self.public = self.out / "data"
        self.private = self.private_out / "data"

    def source(self, name, **changes):
        source = next(s for s in poll_feeds.SOURCES if s.name == name)
        # Without the titles, which have tests of their own.
        changes = {"titles_url": ""} | changes
        return dataclasses.replace(source, url=f"{self.base}/{name}", **changes)

    def serve(self, path, body, status=200, **headers):
        self.server.pages["/" + path] = (status, headers, body.encode())

    def run_poll(self, now, sources, keys=None, private=True, new_domains=False):
        printed = io.StringIO()
        with contextlib.redirect_stdout(printed):
            lines = poll_feeds.run(
                self.out,
                self.private_out if private else None,
                now,
                keys or {},
                "schedule",
                sources,
                f"{self.base}/safebrowsing",
                f"{self.base}/nrd" if new_domains else "",
            )
        self.printed = printed.getvalue()
        return {line["source"]: line for line in lines}

    def rows(self, source):
        data = self.public if source in ("phishunt", "certpl") else self.private
        return [
            row
            for path in sorted((data / source).glob("*/*.csv"))
            for row in poll_feeds.read_csv(path)
        ]

    def written(self, *directories):
        return "".join(
            p.read_text() for d in directories for p in d.rglob("*") if p.is_file()
        )

    def test_writes_each_url_once_and_marks_the_first_poll_as_backfill(self):
        sources = (self.source("openphish"),)
        self.serve("openphish", "http://a.example/x?secret=1\nhttp://b.example/\n")
        first = self.run_poll(BEFORE, sources)["openphish"]
        self.serve("openphish", "http://b.example/\nhttp://c.example/\nhttp://c.example/\n")
        second = self.run_poll(BEFORE + timedelta(minutes=15), sources)["openphish"]

        self.assertEqual((2, "true"), (first["rows_new"], first["backfill"]))
        self.assertEqual((1, "false"), (second["rows_new"], second["backfill"]))
        self.assertEqual(
            ["a.example", "b.example", "c.example"], [r["host"] for r in self.rows("openphish")]
        )
        self.assertNotIn("secret=1", self.written(self.public, self.private) + self.printed)
        self.assertEqual(4, len(poll_feeds.read_csv(self.public / "polls.csv")))

    def test_sends_the_etag_and_records_not_modified(self):
        sources = (self.source("openphish"),)
        self.serve("openphish", "http://a.example/\n", ETag='"v1"')
        self.run_poll(BEFORE, sources)
        line = self.run_poll(BEFORE + timedelta(minutes=15), sources)["openphish"]

        self.assertEqual("not_modified", line["status"])
        self.assertEqual('"v1"', self.server.requests[-1][1]["If-None-Match"])

    def test_reads_the_fields_of_the_feeds(self):
        self.serve(
            "phishunt",
            json.dumps(
                [
                    {
                        "url": "https://Login.Example/a",
                        "company": "Acme, Inc",
                        "first_seen": "2026-12-25T13:01:40.409080+00:00",
                        "malicious_google": False,
                    },
                    {"url": "https://b.example/", "malicious_urlscan": True},
                ]
            ),
        )
        self.serve(
            "phishstats&_p=0",
            json.dumps([{"url": "http://c.example/", "date": "2026-12-25T10:00:00.000Z"}]),
        )
        self.serve(
            "phishtank",
            "phish_id,url,submission_time\n1,http://d.example/,2026-12-25T13:09:37+00:00\n",
        )
        names = ("phishunt", "phishstats", "phishtank")
        self.run_poll(BEFORE, tuple(self.source(n) for n in names), {"PHISHSTATS_KEY": KEY})

        login, b = self.rows("phishunt")
        self.assertEqual(
            ("login.example", "2026-12-25T13:01:40Z", "true", "Acme, Inc"),
            (login["host"], login["first_seen"], login["ct_only"], login["company"]),
        )
        self.assertEqual("false", b["ct_only"])
        self.assertEqual("2026-12-25T10:00:00Z", self.rows("phishstats")[0]["first_seen"])
        self.assertEqual("2026-12-25T13:09:37Z", self.rows("phishtank")[0]["first_seen"])

    def test_keeps_the_first_time_of_a_certpl_domain_and_never_samples_it(self):
        host, *_ = sampled_hosts(1)
        entry = {"RegisterPositionId": 1, "DomainAddress": host, "DeleteDate": None}
        other = {"DomainAddress": "Other.Example", "InsertDate": "2027-01-02T09:30:00+01:00"}
        late = entry | {"InsertDate": "2027-01-02T09:00:00+00:00"}
        early = entry | {"InsertDate": "2027-01-01T08:00:00+00:00"}
        self.serve("certpl", json.dumps([other, late, early, {"DomainAddress": None}, "x"]))
        line = self.run_poll(INSIDE, (self.source("certpl"),))["certpl"]

        self.assertEqual(("ok", 2), (line["status"], line["rows_new"]))
        self.assertEqual(
            {host: "2027-01-01T08:00:00Z", "other.example": "2027-01-02T08:30:00Z"},
            {row["host"]: row["first_seen"] for row in self.rows("certpl")},
        )
        self.assertFalse((self.private / "sb_sample.csv").exists())

    def test_records_failures_and_goes_on(self):
        self.serve("phishtank", "gone", status=410)
        self.serve("phishunt", "<html>", status=200)
        self.serve("openphish", "http://a.example/\n")
        lines = self.run_poll(
            BEFORE,
            tuple(self.source(n) for n in ("phishtank", "phishunt", "openphish")),
        )

        self.assertEqual("http_410", lines["phishtank"]["status"])
        self.assertEqual("bad_format", lines["phishunt"]["status"])
        self.assertEqual("ok", lines["openphish"]["status"])

    def test_does_not_follow_a_redirect_to_an_unknown_address(self):
        self.serve("openphish", "", status=302, Location=f"{self.base}/elsewhere")
        self.serve("elsewhere", "http://a.example/\n")
        line = self.run_poll(BEFORE, (self.source("openphish"),))["openphish"]

        self.assertEqual("moved_302", line["status"])
        self.assertEqual(["/openphish"], [path for path, _, _ in self.server.requests])

    def test_requests_an_hourly_source_once_in_four_slots(self):
        sources = (self.source("phishtank"),)
        self.serve("phishtank", "gone", status=410)
        statuses = [
            self.run_poll(BEFORE + timedelta(minutes=15 * i), sources)["phishtank"]["status"]
            for i in range(5)
        ]

        self.assertEqual(["http_410"] + ["skipped_interval"] * 3 + ["http_410"], statuses)

    def test_samples_only_hosts_first_listed_inside_the_window(self):
        old, both, backfilled = sampled_hosts(3, "old")
        fresh, *_ = sampled_hosts(1, "fresh")
        sources = (self.source("openphish"), self.source("phishtank"))
        header = "phish_id,url,submission_time\n"
        self.serve("openphish", f"http://{backfilled}/\n")
        self.serve("phishtank", f"{header}1,http://{old}/,2026-12-01T00:00:00+00:00\n")
        self.run_poll(BEFORE, sources)
        self.serve("openphish", f"http://{backfilled}/2\nhttp://{fresh}/\nhttp://{old}/\n")
        self.serve("phishtank", f"{header}2,http://{both}/,2027-01-02T09:00:00+00:00\n")
        self.run_poll(INSIDE, sources)

        sample = poll_feeds.read_csv(self.private / "sb_sample.csv")
        self.assertEqual({fresh, both}, {row["host"] for row in sample})

    def test_stops_sampling_at_200(self):
        hosts = sampled_hosts(205)
        self.serve("openphish", "http://first.invalid/\n")
        sources = (self.source("openphish"),)
        self.run_poll(BEFORE, sources)
        self.serve("openphish", "".join(f"http://{h}/\n" for h in hosts))
        self.run_poll(INSIDE, sources)

        self.assertEqual(200, len(poll_feeds.read_csv(self.private / "sb_sample.csv")))

    def test_before_the_window_only_tests_the_key(self):
        self.serve("safebrowsing", "{}")
        line = self.run_poll(BEFORE, (), {"SAFEBROWSING_KEY": KEY})["safebrowsing"]

        self.assertEqual("key_ok", line["status"])
        self.assertFalse((self.private / "sb_checks.csv").exists())
        path, headers, body = self.server.requests[0]
        self.assertEqual("/safebrowsing", path)
        self.assertEqual(KEY, {k.lower(): v for k, v in headers.items()}["x-goog-api-key"])
        self.assertIn(poll_feeds.SAFE_BROWSING_TEST_URL, body.decode())

    def test_checks_the_sampled_hosts_younger_than_48_hours(self):
        listed, unlisted = sampled_hosts(2)
        self.private.mkdir(parents=True)
        (self.private / "sb_sample.csv").write_text(
            "host,first_listed,sampled_at\n"
            f"{listed},2027-01-02T00:00:00Z,x\n"
            f"{unlisted},2027-01-01T11:00:00Z,x\n"
            "too.old,2026-12-31T00:00:00Z,x\n"
        )
        match = {"matches": [{"threat": {"url": f"http://{listed}/"}}]}
        self.serve("safebrowsing", json.dumps(match))
        self.run_poll(INSIDE, (), {"SAFEBROWSING_KEY": KEY})

        self.assertFalse((self.public / "sb_checks.csv").exists())
        self.assertNotIn(listed, self.written(self.public) + self.printed)
        self.assertEqual("", poll_feeds.read_csv(self.public / "polls.csv")[0]["rows_new"])
        with (self.private / "sb_checks.csv").open() as f:
            checks = {row["host"]: row["listed"] for row in csv.DictReader(f)}
        self.assertEqual({listed: "true", unlisted: "false"}, checks)

    def test_never_prints_the_key(self):
        self.serve("safebrowsing", f"bad key {KEY}", status=403)
        for key in (KEY, KEY + "\nX-Injected: 1"):
            line = self.run_poll(BEFORE, (), {"SAFEBROWSING_KEY": key})["safebrowsing"]
            self.assertIn(line["status"], ("http_403", "error_ValueError"))
            self.assertNotIn(KEY, self.printed + self.written(self.public, self.private))

    def test_skips_safe_browsing_without_a_key(self):
        line = self.run_poll(BEFORE, ())["safebrowsing"]

        self.assertEqual("no_key", line["status"])
        self.assertEqual([], self.server.requests)

    def test_publishes_rows_of_public_sources_only_and_counts_of_all(self):
        self.serve("phishunt", json.dumps([{"url": "http://open.example/"}]))
        self.serve("openphish", "http://closed.example/\n")
        self.run_poll(BEFORE, (self.source("phishunt"), self.source("openphish")))

        public = self.written(self.public)
        self.assertIn("open.example", public)
        self.assertNotIn("closed.example", public + self.printed)
        self.assertNotIn("open.example", self.printed)
        self.assertEqual(["closed.example"], [r["host"] for r in self.rows("openphish")])
        counts = {r["source"]: r["rows_new"] for r in poll_feeds.read_csv(self.public / "polls.csv")}
        self.assertEqual(("1", "1"), (counts["phishunt"], counts["openphish"]))
        self.assertFalse((self.private / "phishunt").exists())

    def test_without_the_private_repository_skips_the_restricted_sources(self):
        self.serve("phishunt", json.dumps([{"url": "http://open.example/"}]))
        lines = self.run_poll(
            BEFORE,
            (self.source("phishunt"), self.source("openphish")),
            {"SAFEBROWSING_KEY": KEY},
            private=False,
        )

        self.assertEqual("ok", lines["phishunt"]["status"])
        self.assertEqual("skipped_no_private_repo", lines["openphish"]["status"])
        self.assertEqual("skipped_no_private_repo", lines["safebrowsing"]["status"])
        self.assertEqual(["/phishunt"], [path for path, _, _ in self.server.requests])
        self.assertFalse(self.private_out.exists())
        self.assertFalse((self.public / "sb_sample.csv").exists())

    def page(self, number, *hosts):
        items = [{"url": f"http://{h}/", "date": "2027-01-02T09:00:00.000Z"} for h in hosts]
        self.serve(f"phishstats&_p={number}", json.dumps(items))

    def test_reads_api_pages_until_nothing_is_new_with_the_key_in_a_header(self):
        sources = (self.source("phishstats", page_size=2, max_pages=3, min_interval_s=0),)
        keys = {"PHISHSTATS_KEY": KEY}
        self.page(0, "a.example", "b.example")
        self.page(1, "c.example")
        first = self.run_poll(INSIDE, sources, keys)["phishstats"]
        self.page(0, "d.example", "a.example")
        self.page(1, "b.example", "c.example")
        second = self.run_poll(INSIDE + timedelta(hours=2), sources, keys)["phishstats"]

        self.assertEqual((3, 1), (first["rows_new"], second["rows_new"]))
        self.assertEqual(("ok", "ok"), (first["status"], second["status"]))
        paths = [path for path, _, _ in self.server.requests if path != "/safebrowsing"]
        self.assertEqual(["/phishstats&_p=0", "/phishstats&_p=1"] * 2, paths)
        headers = {k.lower(): v for k, v in self.server.requests[0][1].items()}
        self.assertEqual(KEY, headers["x-api-key"])
        self.assertNotIn(KEY, "".join(paths) + self.printed + self.written(self.private))

    def test_stops_at_the_page_cap_and_says_so(self):
        sources = (self.source("phishstats", page_size=1, max_pages=2, min_interval_s=0),)
        keys = {"PHISHSTATS_KEY": KEY}
        self.page(0, "a.example")
        self.page(1, "b.example")
        self.run_poll(INSIDE, sources, keys)
        self.page(0, "c.example")
        self.page(1, "d.example")
        line = self.run_poll(INSIDE + timedelta(hours=2), sources, keys)["phishstats"]

        self.assertEqual(("ok_page_cap", 2), (line["status"], line["rows_new"]))

    def titles_source(self):
        return self.source(
            "phishstats",
            page_size=2,
            max_pages=1000,
            min_interval_s=0,
            titles_url=self.base + "/older?after={after}",
        )

    def older(self, after, *entries):
        items = [{"url": f"http://{h}/", "date": d, "title": t} for h, d, t in entries]
        self.serve(f"older?after={after}", json.dumps(items))

    def test_stores_titles_privately_and_fetches_the_older_ones_once(self):
        keys = {"PHISHSTATS_KEY": KEY}
        self.page(0, "new.example")
        self.older(
            "2026-12-13T23:59:59Z",
            ("a.example", "2026-12-14T10:00:00.000Z", "Bank,\n Log  in"),
            ("b.example", "2026-12-14T11:00:00.000Z", None),
        )
        self.older(
            "2026-12-14T10:59:59Z",
            ("b.example", "2026-12-14T11:00:00.000Z", None),
            ("c.example", "2026-12-14T11:00:00.000Z", "Secret title"),
        )
        self.older("2026-12-14T11:00:00Z", ("new.example", "2027-01-02T09:00:00.000Z", "x"))
        lines = self.run_poll(INSIDE, (self.titles_source(),), keys)

        self.assertEqual(
            ("ok", 5, 3),
            tuple(lines["phishstats_titles"][k] for k in ("status", "rows_feed", "rows_new")),
        )
        self.assertEqual(
            {"new.example": "", "a.example": "Bank, Log in", "b.example": "", "c.example": "Secret title"},
            {row["host"]: row["title"] for row in self.rows("phishstats_titles")},
        )
        self.assertEqual(["new.example"], [r["host"] for r in self.rows("phishstats")])
        shown = self.written(self.public) + self.printed
        for secret in ("Secret title", "a.example", KEY):
            self.assertNotIn(secret, shown)

        asked = len(self.server.requests)
        lines = self.run_poll(INSIDE + timedelta(hours=2), (self.titles_source(),), keys)
        self.assertNotIn("phishstats_titles", lines)
        self.assertEqual(asked + 1, len(self.server.requests))

    def test_goes_on_with_older_titles_the_next_day(self):
        self.page(0, "new.example")
        entry = ("a.example", "2026-12-14T10:00:00.000Z", "A")
        self.older("2026-12-13T23:59:59Z", entry, entry)
        self.older("2026-12-14T09:59:59Z", entry)
        keys = {"PHISHSTATS_KEY": KEY}
        limit = poll_feeds.TITLE_REQUESTS_PER_DAY
        poll_feeds.TITLE_REQUESTS_PER_DAY = 1
        try:
            statuses = [
                self.run_poll(INSIDE + timedelta(hours=h), (self.titles_source(),), keys)[
                    "phishstats_titles"
                ]["status"]
                for h in (0, 2, 24)
            ]
        finally:
            poll_feeds.TITLE_REQUESTS_PER_DAY = limit
        self.assertEqual(["partial_daily_limit", "partial_daily_limit", "ok"], statuses)

    def new_domains(self):
        return [poll_feeds.read_new_domains(p) for p in poll_feeds.new_domain_files(self.private)]

    def poll_new(self, now, private=True):
        return self.run_poll(now, (), private=private, new_domains=True)["nrd"]

    def test_stores_new_domains_once_a_day_as_hashes(self):
        def hashed(*names):
            return {hashlib.sha256(n.encode()).digest()[:8] for n in names}

        self.serve("nrd", "# a list\n\nold.example\nBoth.example\r\n")
        line = self.poll_new(BEFORE)
        self.assertEqual(("ok", 2, 2, "true"), tuple(
            line[k] for k in ("status", "rows_feed", "rows_new", "backfill")))
        self.serve("nrd", "both.example\nnew.example\n")
        later = BEFORE + timedelta(hours=1)
        self.assertEqual("skipped_interval", self.poll_new(later)["status"])
        next_day = BEFORE + timedelta(days=1)
        line = self.poll_new(next_day)
        self.assertEqual((2, 1, "false"), (line["rows_feed"], line["rows_new"], line["backfill"]))
        self.assertEqual([(BEFORE, hashed("old.example", "both.example")),
                          (next_day, hashed("new.example"))], self.new_domains())
        # A day without a new domain leaves no file, a domain that comes back is not new.
        self.serve("nrd", "old.example\n")
        self.assertEqual(0, self.poll_new(BEFORE + timedelta(days=2))["rows_new"])
        self.assertEqual(2, len(self.new_domains()))
        for file in poll_feeds.new_domain_files(self.private):
            self.assertNotIn(b"example", gzip.decompress(file.read_bytes()))
        self.assertFalse((self.public / "nrd").exists())
        self.assertNotIn("example", self.printed)

    def test_tries_again_the_same_day_when_the_new_domains_do_not_come(self):
        self.serve("nrd", "", 503)
        self.assertEqual("http_503", self.poll_new(BEFORE)["status"])
        self.serve("nrd", "nothing here\n")
        self.assertEqual("no_rows", self.poll_new(BEFORE)["status"])
        self.serve("nrd", "a.example\n")
        self.assertEqual("ok", self.poll_new(BEFORE)["status"])
        self.assertEqual("skipped_no_private_repo",
                         self.poll_new(BEFORE, private=False)["status"])

    def test_a_damaged_file_of_new_domains_is_not_read(self):
        path = self.private / "nrd/2026-12-26/1007.bin.gz"
        poll_feeds.write_new_domains(path, BEFORE, {b"12345678"})
        path.write_bytes(gzip.compress(gzip.decompress(path.read_bytes())[:-1]))
        with self.assertRaises(poll_feeds.FormatError):
            poll_feeds.read_new_domains(path)
        # The feeds are still collected and the list is tried again.
        self.serve("nrd", "a.example\n")
        self.serve("openphish", "http://a.example/x\n")
        for minutes in (0, 15):
            lines = self.run_poll(BEFORE + timedelta(minutes=minutes),
                                  (self.source("openphish"),), new_domains=True)
            self.assertEqual("error_FormatError", lines["nrd"]["status"])
        self.assertEqual(1, len(self.rows("openphish")))

    def test_does_not_ask_an_api_without_its_key(self):
        line = self.run_poll(BEFORE, (self.source("phishstats"),))["phishstats"]

        self.assertEqual("no_key", line["status"])
        self.assertEqual([], self.server.requests)

    def test_reports_delay_and_missed_slots(self):
        at = datetime(2027, 1, 2, 10, 6, 59, tzinfo=timezone.utc)
        self.run_poll(at, ())
        self.run_poll(at + timedelta(minutes=46), ())

        first, second = poll_feeds.read_csv(self.public / "cron.csv")
        self.assertEqual(("2027-01-02T09:52:00Z", "899"), (first["scheduled_at"], first["delay_s"]))
        self.assertEqual("2027-01-02T10:52:00Z", second["scheduled_at"])
        self.assertEqual("3", second["missed_slots"])
        self.assertIn("3 scheduled slot(s) without a run", self.printed)


if __name__ == "__main__":
    unittest.main()
