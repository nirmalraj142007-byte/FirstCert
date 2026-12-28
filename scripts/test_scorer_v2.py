"""Training of scorer v2 and the comparison of detectors, on made-up data."""

import csv
import tempfile
import unittest
from pathlib import Path

import numpy as np

import compare_detectors as compare
import phished_brands
import train_scorer as train


def record(domain, brand, listed, suffix=0, cls=0, keyword=0, suppressed=0):
    return (domain, brand, suffix, cls, 1, keyword, 0, 0, 8, suppressed, listed)


class Training(unittest.TestCase):
    def data(self):
        """Brand 0 is attacked, brand 1 is an ordinary word, brand 2 has few listings."""
        r = []
        for i in range(400):
            r.append(record(1_000 + i, 0 if i < 300 else 1, 1, keyword=i % 2))
        for i in range(4_000):
            r.append(record(10_000 + i, 0 if i < 40 else 1, 0, keyword=i % 10 == 0))
        for i in range(6):
            r.append(record(50_000 + i, 2, 1, suppressed=1))
        r.append(record(1_000, 1, 1, cls=2))  # a second match of a listed domain
        return train.Data(np.array(r + r[:50], train.RECORD), 4, 1)

    def test_an_attacked_brand_gets_the_higher_weight(self):
        d = self.data()
        every = np.ones(len(d.start), bool)
        weight, own = d.table("brand", d.usable(d.freed_brands(every)).nonzero()[0], 1)
        self.assertEqual([True, True, False, False], own.tolist())
        self.assertGreater(weight[0], 1)
        self.assertLess(weight[1], 0)
        self.assertEqual(weight[2], weight[3])  # shared
        # 300 of 406 listed and 40 of 4,000 other domains, with one pseudo listing
        ratio = 406 / 4_000
        self.assertAlmostEqual(np.log(301 / (40 + 1 / ratio) / ratio), weight[0])

    def test_five_listings_free_a_whole_word(self):
        d = self.data()
        every = np.ones(len(d.start), bool)
        self.assertTrue(d.freed_brands(every)[2])
        few = every.copy()
        few[np.flatnonzero(d.rows["domain"][d.start] >= 50_000)[:2]] = False
        self.assertFalse(d.freed_brands(few)[2])

    def test_the_fit_separates_and_the_configuration_gives_its_scores(self):
        d = self.data()
        every = np.ones(len(d.start), bool)
        m = train.Model(d, every, 1, 0.1)
        self.assertEqual((406, 4_000), (m.positives, m.negatives))
        score = m.scores(every)
        self.assertGreater(score[d.listed].mean(), score[~d.listed].mean() + 1)
        lists = {"keywordsFile": "k", "ordinaryWordsFile": "o", "approxMinBrandLength": 7}
        c = train.configuration(m, ["a", "b", "c", "d"], ["com"], lists)
        self.assertEqual({"a", "b"}, set(c["brands"]))
        self.assertEqual({"com"}, set(c["suffixes"]))
        # Brand 0 as a whole word, a part, with a keyword, length 8.
        total = (c["base"] + c["brands"]["a"] + c["suffixes"]["com"] + c["matchClass"]["EXACT_WORD"]
                 + c["place"]["PART"] + c["keyword"] + c["digits"][0] + c["hyphens"][0]
                 + c["labelLength"]["weights"][1])
        at = np.flatnonzero(d.rows["domain"][d.start] == 1_001)[0]
        self.assertAlmostEqual(score[at] - np.log(406 / 4_000), total, places=3)

    def test_newton_reaches_the_known_optimum(self):
        # 30 of 100 and a constant only: the logit of 0.3.
        x = np.zeros((100, train.COLUMNS), np.float32)
        x[:, -1] = 1
        y = np.r_[np.ones(30), np.zeros(70)]
        w = train.regression(x, y, np.ones(100), 1, np.zeros(train.COLUMNS))
        self.assertAlmostEqual(np.log(0.3 / 0.7), w[-1], places=4)

    def test_best_rows(self):
        best = train.best_rows(np.array([0, 0, 0, 2, 5, 5]), np.array([1, 3, 3, -1, 2, 1.0]))
        self.assertEqual([1, 3, 4], best.tolist())


class Comparison(unittest.TestCase):
    def test_the_cut_takes_exactly_the_first_places(self):
        scores = {f"d{i}.com": float(i // 10) for i in range(400)}
        cut = compare.cut_of(scores)
        self.assertEqual(compare.CUT, len(compare.caught(scores, cut)))
        self.assertNotIn("low.com", compare.caught({"low.com": 26.99}, cut))
        self.assertIn("high.com", compare.caught({"high.com": 28.0}, cut))

    def test_fewer_domains_than_places_catch_everything(self):
        self.assertIsNone(compare.cut_of({"a.com": 1.0}))
        self.assertEqual({"b.com"}, compare.caught({"b.com": 0.5}, None))

    def test_scores_compare_as_in_the_database(self):
        # As float32 these are equal, so the hash decides.
        self.assertEqual(compare.place("a.com", 1.1)[0], compare.place("b.com", 1.1 + 1e-9)[0])


class Brands(unittest.TestCase):
    ranks = {"bank": 50, "bankofamerica": 300, "paypal": 90, "tiny": 90_000, "home": 20, "abc": 5}

    def test_the_longest_run_of_words_then_the_best_rank(self):
        def label(title):
            return phished_brands.title_label(title, self.ranks, {"home"})
        self.assertEqual("bankofamerica", label("Bank of America | paypal"))
        self.assertEqual("bank", label("PayPal, Bank"))
        self.assertIsNone(label("Home - tiny ABC"))
        self.assertIsNone(label(""))
        self.assertEqual("tiny", phished_brands.company_label("Tiny!", self.ranks))

    def test_only_rows_of_the_days(self):
        with tempfile.TemporaryDirectory() as tmp:
            file = Path(tmp) / "2026-12-25" / "1552.csv"
            file.parent.mkdir()
            with file.open("w", newline="") as f:
                csv.writer(f).writerows([["first_seen", "title"], ["2026-12-13T23:59:59Z", "a"],
                                         ["2026-12-14T00:00:00Z", "b, c"], ["2026-12-28T00:00:00Z", "d"]])
            found = [r["title"] for r in phished_brands.rows(Path(tmp), "2026-12-14", "2026-12-28")]
        self.assertEqual(["b, c"], found)


if __name__ == "__main__":
    unittest.main()
