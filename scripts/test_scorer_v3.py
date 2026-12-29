"""Tests of the training and the rehearsal of scorer v3 on made-up data."""

import tempfile
import unittest
from pathlib import Path

import numpy as np

import rehearsal_tables
import rehearse
import scorer_v3 as v3
import stored_domains
import volume_check

DAY = v3.DAY
END = v3.millis("2026-12-10T00:00:00Z")


def listed(*listings, tranco=False, hosting=False):
    return v3.Listed(tranco, hosting, list(listings))


class TrainingData(unittest.TestCase):
    def test_positives(self):
        table = {
            "new.com": listed(("a.new.com", "OPENPHISH", END - 45 * DAY, END - 46 * DAY),
                              ("b.new.com", "PHISHTANK", END, END)),
            "old.com": listed(("old.com", "PHISHTANK", v3.millis("2025-11-30T23:59:59Z"), 0),
                              ("old.com", "PHISHUNT", END - DAY, END - DAY)),
            "late.com": listed(("late.com", "PHISHUNT", END, END)),
            "polish.pl": listed(("polish.pl", "CERTPL", END - DAY, END - DAY)),
            "early-in-poland.pl": listed(("early-in-poland.pl", "CERTPL", END - 90 * DAY, 0),
                                         ("early-in-poland.pl", "PHISHSTATS", END - DAY, END - DAY)),
            "popular.com": listed(("popular.com", "PHISHUNT", END - DAY, END - DAY), tranco=True),
            "in-the-test.com": listed(("in-the-test.com", "PHISHUNT", END - DAY, END - DAY)),
            "a.big.app": listed(("a.big.app", "PHISHUNT", END - DAY, END - DAY), hosting=True),
            "a.small.app": listed(("a.small.app", "PHISHUNT", END - DAY, END - DAY), hosting=True),
        }
        found = v3.positives(table, END, {"big.app"}, {"in-the-test.com"})
        self.assertEqual({"new.com", "early-in-poland.pl", "a.big.app"}, set(found))
        self.assertAlmostEqual(0.5, found["new.com"][0])
        self.assertEqual({"a.new.com"}, found["new.com"][1])
        self.assertAlmostEqual(0.25, found["early-in-poland.pl"][0])

    def test_hosters_have_enough_sites(self):
        domains = {f"s{i}.big.app": True for i in range(v3.SITES_OF_A_HOSTER)}
        domains |= {f"s{i}.small.app": True for i in range(v3.SITES_OF_A_HOSTER - 1)}
        domains |= {f"s{i}.com": False for i in range(v3.SITES_OF_A_HOSTER)}
        self.assertEqual({"big.app"}, v3.hosters(domains))

    def test_negatives(self):
        domains = {"a.com": False, "listed.com": False, "test.com": False,
                   "x.big.app": True, "x.small.app": True}
        self.assertEqual({"a.com", "x.big.app"},
                         v3.negatives(domains, {"listed.com": None}, {"big.app"}, {"test.com"}))

    def test_names_are_grouped_and_limited(self):
        with tempfile.TemporaryDirectory() as folder:
            names = Path(folder) / "names.tsv"
            many = sorted(f"n{i}.b.com" for i in range(50))
            names.write_text("a.com\ta.com\n" + "".join(f"b.com\t{n}\n" for n in many)
                             + "c.com\tc.com\n")
            t = v3.write_names({"evil.com": (0.5, {"y.evil.com", "x.evil.com"})},
                               {"b.com", "c.com"}, names, Path(folder) / "train.tsv")
            lines = t.names.read_text().splitlines()
            self.assertEqual(["evil.com\tx.evil.com", "evil.com\ty.evil.com"], lines[:2])
            self.assertEqual([2, v3.NAMES_OF_A_DOMAIN, 1], t.counts.tolist())
            self.assertEqual([0.5, 1, 1], t.weights.tolist())
            with self.assertRaises(ValueError):
                v3.write_names({}, {"missing.com"}, names, Path(folder) / "train.tsv")


class Fit(unittest.TestCase):
    def test_features_are_counted_once_per_domain(self):
        rng = np.random.default_rng(1)
        rows = rng.integers(1, 9, 400)
        domain = np.sort(rng.integers(0, 90, 400)).astype(np.int32)
        features = rng.integers(-40, 40, rows.sum()).astype(np.int32)
        expected = {}
        for f, d in zip(features.tolist(), np.repeat(domain, rows).tolist()):
            expected.setdefault(f, set()).add(d)
        saved = v3.BLOCK
        for v3.BLOCK in (1, 100, saved):
            values, numbers = v3.domains_with(features, rows, domain)
            self.assertEqual({f: len(d) for f, d in expected.items()},
                             dict(zip(values.tolist(), numbers.tolist())))
            self.assertEqual(sorted(expected), values.tolist())
        v3.BLOCK = 100
        kept = np.array(sorted(expected)[::3], np.int32)
        indices, starts = v3.columns(features, rows, kept)
        v3.BLOCK = saved
        at = np.r_[0, np.cumsum(rows)]
        for i in range(len(rows)):
            row = [f for f in features[at[i]:at[i + 1]].tolist() if f in set(kept.tolist())]
            self.assertEqual(row, kept[indices[starts[i]:starts[i + 1]]].tolist())

    def test_fit_and_configuration(self):
        """Feature 7 (a piece) and a brand feature mark the listed domains, feature 9 nothing."""
        brand = np.array([6 << v3.KIND_SHIFT | 5], np.uint32).view(np.int32)[0]
        with tempfile.TemporaryDirectory() as folder:
            folder = Path(folder)
            rows, counts = [], []
            for i in range(1_200):
                rows += [sorted([brand, 7, 9]) if i < 200 else [9, 1_000 + i]]
                counts.append(1)
            rows += [[], [9]]  # a name that repeats another one, and the second name of a domain
            counts.append(2)
            np.array([len(r) for r in rows], "<i4").tofile(folder / "p.counts")
            np.array([f for r in rows for f in r], "<i4").tofile(folder / "p")
            t = v3.Training(None, 200, np.r_[np.full(200, 0.5), np.ones(1_001)], np.array(counts))
            data = v3.Data(t, folder / "p")
            self.assertEqual([brand, 7, 9], data.features.tolist())
            self.assertEqual((1_201, 3), data.x.shape)
            self.assertEqual(1, data.weight[-1])
            self.assertAlmostEqual(np.log(100 / 1_001), data.prior)
            weights, base = v3.fit(data)
            self.assertGreater(weights[1], 1)
            self.assertGreater(weights[0], 1)
            path = v3.write_config(folder / "config", "s", data.features, weights, base)
            table = np.frombuffer((folder / "config/s.weights").read_bytes(),
                                  [("feature", ">i4"), ("weight", ">f4")])
            self.assertEqual([brand, 7, 9], table["feature"].tolist())
            np.testing.assert_array_equal(weights, table["weight"])
            self.assertIn('"model": "hashed-linear"', path.read_text())
            data.without_brands()
            blind, _ = v3.fit(data)
            self.assertEqual(0, blind[0])
            self.assertGreater(blind[1], weights[1])


class Volume(unittest.TestCase):
    def test_both_numbers_must_be_large_enough(self):
        def enough(own, on_hosting):
            hosting = {f"{i}.example": i >= own for i in range(own + on_hosting)}
            scores = dict.fromkeys(hosting, 2.5) | {"low.example": 2.4}
            return volume_check.count(scores, 2.5, hosting | {"low.example": False})["enough"]

        self.assertTrue(enough(500, 250))
        self.assertFalse(enough(500, 249))
        self.assertFalse(enough(499, 251))


class Stored(unittest.TestCase):
    def test_counts_the_first_domains_without_a_stored_alert(self):
        best = {"a.example": 9.0, "b.example": 8.0, "c.example": 7.0, "d.example": 6.0}
        stored = {"a.example": 9.0, "c.example": 5.0}
        self.assertEqual({"places": 3, "lost": 1, "stored_with_a_lower_score": 1},
                         stored_domains.lost(best, stored, 3))
        self.assertEqual({"places": 4, "lost": 2, "stored_with_a_lower_score": 1},
                         stored_domains.lost(best, stored, 500))


class Rehearsal(unittest.TestCase):
    def test_only_domains_listed_six_hours_later_count(self):
        hour = 3_600_000
        table = {
            "good.com": listed(("good.com", "PHISHTANK", 9 * hour, 9 * hour)),
            "soon.com": listed(("soon.com", "PHISHTANK", 6 * hour, 6 * hour)),
            "worst.com": listed(("worst.com", "OPENPHISH", 14 * hour, 2 * hour)),
            "before.com": listed(("before.com", "CERTPL", 0, 0),
                                 ("before.com", "PHISHTANK", 9 * hour, 9 * hour)),
            "polish.pl": listed(("polish.pl", "CERTPL", 9 * hour, 9 * hour)),
            "popular.com": listed(("popular.com", "PHISHTANK", 9 * hour, 0), tranco=True),
        }
        first = dict.fromkeys([*table, "unlisted.com"], hour)
        self.assertEqual({"good.com": {"PHISHTANK"}}, rehearse.test_domains(table, first))
        first["soon.com"] = 0
        self.assertIn("soon.com", rehearse.test_domains(table, first))

    def test_campaigns(self):
        found = rehearse.campaigns(
            {"allegro-1.sbs", "my-allegro.click", "allegro.top", "all3gro.top", "ab12.xyz", "cd34.xyz", "ef56.top",
             "lonely.com"})
        self.assertEqual({"my-allegro.click", "allegro-1.sbs", "allegro.top"}, found[0])
        self.assertEqual({"ab12.xyz", "cd34.xyz"}, found[1])
        self.assertEqual(5, len(found), "there are no more keys")

    def test_catches_are_joined_into_campaigns_through_others(self):
        # The first and the last share no key, but both share one with the second.
        chain = {"ledgerone.example", "ledgeronwallets.example", "mywallets.example"}
        self.assertFalse(rehearse.campaign_keys("ledgerone.example")
                         & rehearse.campaign_keys("mywallets.example"))
        joined = rehearsal_tables.joined_campaigns(chain | {"other.example"})
        self.assertEqual([{"other.example"}, chain], sorted(joined, key=len))
        self.assertEqual([], rehearsal_tables.joined_campaigns(set()))

    def test_places(self):
        # 0.1 and most others are not float32 numbers: rounding must not drop a tie at the cut.
        scores = {f"d{i}.com": i // 9 / 10 for i in range(400)}
        top = rehearse.ranked(scores, 125)
        self.assertEqual(125, len(top))
        everything = sorted((rehearse.baselines.place(d, s), d) for d, s in scores.items())
        self.assertEqual(everything[:125], top)
        hits = rehearse.caught(scores, scores, 125)
        self.assertEqual({d for _, d in top}, hits)
        self.assertEqual({"d1.com"}, rehearse.caught(scores, {"d1.com": 500.0, "d2.com": 1.0}, 125))
        self.assertEqual({"d1.com"}, rehearse.caught({"d1.com": 1.0}, {"d1.com": 1.0}, 125))

    def test_the_decision(self):
        def caught(all_, own):
            return {"all": all_, "own domains": own}
        places = {"a": 100, "b": 3}
        for v2, new, hosting, result in (
                (caught(5, 3), caught(6, 3), places, "v3"),
                (caught(5, 3), caught(5, 4), places, "stop"),
                (caught(5, 3), caught(9, 2), places, "stop"),
                (caught(5, 3), caught(9, 3), {"a": 101, "b": 3}, "stop")):
            self.assertEqual(result, rehearse.decision({"v2": v2, "v3": new}, hosting)["result"])


if __name__ == "__main__":
    unittest.main()
