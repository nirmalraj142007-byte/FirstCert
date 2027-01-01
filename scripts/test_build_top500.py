"""Tests of build_top500.py, with names made up for them."""

import csv
import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import build_top500 as top
import poll_feeds


class MappingTest(unittest.TestCase):
    ranks = {"acme": 5, "acmebank": 50, "shopper": 70, "zeta": 90, "rare": 20_000, "login": 3,
             "parked": 8, "kana": 9}
    aliases = top.Aliases([
        {"name": "Acme", "label": "acme"}, {"name": "Acme Bank", "label": "acmebank"},
        {"name": "ab", "label": "zeta"}, {"name": "カナ銀行", "label": "kana"},
        {"name": "Parked", "label": ""}], ranks)

    def title(self, text):
        return top.title_label(text, self.aliases, self.ranks, {"login"})

    def test_the_longest_alias_wins(self):
        self.assertEqual("acmebank", self.title("Login - ACME bank | Acme"))
        self.assertEqual("acme", self.title("Buy a Shopper at Acme"))

    def test_an_alias_is_a_whole_word_except_in_japanese(self):
        self.assertEqual("zeta", self.title("AB: login"))
        self.assertIsNone(self.title("about cab"))
        self.assertEqual("kana", self.title("今すぐカナ銀行ログイン"))

    def test_without_an_alias_the_rule_of_the_provisional_list(self):
        self.assertEqual("shopper", self.title("My Shop per day"))
        for title in ("Login", "Rare", "Parked", "404", ""):
            self.assertIsNone(self.title(title), title)
        self.assertEqual("shopper", self.title("Shopper is parked"))

    def test_lookalike_letters_are_read_as_latin(self):
        for title in ("Aсme", "Αcmé".replace("Α", "A"), "ꓮꓚꓟꓰ", "ＡＣＭＥ"):
            self.assertEqual("acme", self.title(title), title)

    def test_companies(self):
        def company(name):
            return top.company_label(name, self.aliases, self.ranks)
        self.assertEqual("acmebank", company("acmebank"))
        self.assertEqual("rare", company("Rare!"))
        self.assertEqual("zeta", company("ab"))
        self.assertIsNone(company("abc"))
        self.assertIsNone(company(""))

    def test_bad_alias_tables_are_refused(self):
        for rows in ([{"name": "x", "label": "nowhere"}], [{"name": "!", "label": "acme"}],
                     [{"name": "a", "label": "acme"}, {"name": "A", "label": ""}]):
            with self.assertRaises(ValueError):
                top.Aliases(rows, self.ranks)

    def test_the_committed_table_is_valid(self):
        brands = json.loads((top.ROOT / "data/watchlist/watchlist-v1.json").read_text())["brands"]
        ranks = {b["label"]: b["tranco_rank"] for b in brands}
        with (top.OUT / "brand_aliases.csv").open(newline="", encoding="utf-8") as f:
            self.assertGreater(len(top.Aliases(csv.DictReader(f), ranks).labels), 50)


class SourcesTest(unittest.TestCase):
    def test_only_the_window_counts(self):
        self.assertTrue(top.in_window("2026-12-14T00:00:00Z"))
        self.assertTrue(top.in_window("2026-12-31T23:59:59Z"))
        self.assertFalse(top.in_window("2026-12-13T23:59:59Z"))
        self.assertFalse(top.in_window("2027-01-01T00:00:00Z"))

    def test_the_api_adds_only_new_entries_of_the_window(self):
        def entry(url, day, company="acme"):
            return {"url": url, "first_seen": f"{day}T10:00:00Z", "company": company}
        known = {("a.example", poll_feeds.url_digest("https://a.example/"))}
        entries = [entry("https://a.example/", "2026-12-20"),
                   entry("https://b.example/", "2026-12-31", "b"),
                   entry("https://b.example/", "2026-12-31", "b"),
                   entry("https://c.example/", "2027-01-01"),
                   entry("https://d.example/", "2026-12-14", None)]
        self.assertEqual(["b", ""], top.new_companies(entries, known))

    def test_the_api_is_read_page_by_page(self):
        pages = [{"results": [{}] * top.PAGE}, {"results": [{}] * 3}]
        offsets = []

        class Answer:
            def __enter__(self):
                return self

            def __exit__(self, *_):
                return False

            def read(self):
                return json.dumps(pages[len(offsets) - 1]).encode()

        def urlopen(request, timeout):
            offsets.append(request.full_url.split("offset=")[1])
            return Answer()

        with mock.patch.object(top.urllib.request, "urlopen", urlopen), \
                mock.patch.object(top.time, "sleep") as sleep:
            self.assertEqual(top.PAGE + 3, len(top.fetch_phishunt()))
        self.assertEqual(["0", "1000"], offsets)
        self.assertGreaterEqual(sleep.call_args.args[0] * 20, 10)

    def test_a_commit_is_read_without_a_checkout_and_each_listing_once(self):
        with tempfile.TemporaryDirectory() as tmp:
            def git(*args):
                subprocess.run(["git", "-C", tmp, "-c", "user.name=t", "-c", "user.email=t@example.com",
                                *args], check=True, capture_output=True)
            folder = Path(tmp) / "data/f/2026-12-31"
            folder.mkdir(parents=True)
            git("init", "-q")
            row = "h,{},{}T00:00:00Z\n"
            header = "host,url_sha256,first_seen\n"
            (folder / "0100.csv").write_text(header + row.format(1, "2026-12-30") + row.format(2, "2027-01-01"))
            (folder / "0200.csv").write_text(header + row.format(1, "2026-12-30") + row.format(3, "2026-12-31"))
            git("add", ".")
            git("commit", "-qm", "x")
            (folder / "0300.csv").write_text(header + row.format(4, "2026-12-30"))
            self.assertEqual(["1", "3"],
                             [r["url_sha256"] for r in top.read_commit(tmp, "HEAD", "data/f")])


if __name__ == "__main__":
    unittest.main()
