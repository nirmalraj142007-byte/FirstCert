"""results-check: passes without raw results, otherwise fails unless the summaries match them."""

import contextlib
import csv
import io
import json
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import regen

RUN_ID = "20270101T000000Z-abcdef"


ORIGIN = {"run_id": RUN_ID, "env": "local", "git_sha": "0" * 40}


def measurement(engine: str, brands: int, ns: float, **params) -> dict:
    return {
        "params": {"engine": engine, "brands": str(brands)} | params,
        "primaryMetric": {
            "score": ns, "scoreUnit": "ns/op", "scoreConfidence": [ns * 0.9, ns * 1.1],
        },
        "secondaryMetrics": {"gc.alloc.rate.norm": {"score": 500.0}},
    }  # fmt: skip


class ResultsCheckTest(unittest.TestCase):
    def setUp(self):
        root = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, root)
        self.results = root / "results"
        self.raw = self.results / "raw" / "jmh"
        for name, value in (("ROOT", root), ("RAW", self.results / "raw")):
            patch = mock.patch.object(regen, name, value)
            patch.start()
            self.addCleanup(patch.stop)

    def add_raw(self):
        self.raw.mkdir(parents=True)
        rows = [measurement(e, b, 100.0 * b) for e in regen.ENGINES for b in (1000, 10000)]
        (self.raw / f"{RUN_ID}.json").write_text(json.dumps(rows))
        env = {"run_id": RUN_ID, "env": "local", "git_sha": "0" * 40}
        (self.raw / f"{RUN_ID}.env.json").write_text(json.dumps(env))

    def check(self) -> str:
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            regen.check()
        return out.getvalue().strip()

    def test_passes_without_raw_files(self):
        self.assertEqual("no results yet", self.check())
        self.raw.mkdir(parents=True)
        self.assertEqual("no results yet", self.check())

    def test_fails_when_raw_files_have_no_summary(self):
        self.add_raw()
        with self.assertRaisesRegex(SystemExit, "jmh_summary.csv, charts/scaling.svg, jmh.json"):
            self.check()

    def test_fails_when_a_summary_is_missing_or_different(self):
        self.add_raw()
        for name in (regen.SUMMARY, regen.CHART, regen.JMH_JSON):
            regen.regenerate(self.results)
            self.assertIn("up to date", self.check())
            path = self.results / name
            path.write_text(path.read_text() + "x")
            with self.assertRaisesRegex(SystemExit, name):
                self.check()
            path.unlink()
            with self.assertRaisesRegex(SystemExit, name):
                self.check()

    def test_every_raw_file_needs_its_origin(self):
        good = {"run_id": RUN_ID, "env": "local", "git_sha": "0" * 40, "digest": "ab"}
        path = self.results / "raw" / "failure" / f"log_outage_local_{RUN_ID}.json"
        path.parent.mkdir(parents=True)
        path.write_text(json.dumps(good))
        with self.assertRaisesRegex(SystemExit, "failure.json"):
            self.check()
        regen.regenerate(self.results)
        self.assertIn("up to date", self.check())
        published = json.loads((self.results / regen.FAILURE_JSON).read_text())
        self.assertEqual({k: good[k] for k in ("run_id", "env", "git_sha")} | {"runs": [good]}, published)
        for wrong in ({"env": "laptop"}, {"git_sha": "0" * 40 + "-dirty"}, {"run_id": "other"}):
            path.write_text(json.dumps(good | wrong))
            with self.assertRaisesRegex(SystemExit, next(iter(wrong))):
                self.check()
        for missing in ("env", "git_sha", "run_id"):
            path.write_text(json.dumps({k: v for k, v in good.items() if k != missing}))
            with self.assertRaisesRegex(SystemExit, missing):
                self.check()

    def test_the_page_gets_the_columns_of_the_summary_whatever_they_are(self):
        self.add_raw()
        regen.regenerate(self.results)
        summary = self.results / "other.csv"
        summary.write_text("path,engine,p99,run_id,env,git_sha\ntypo,new,1.5,r2,aws,ab\ntypo,old,,r1,local,cd\n")
        regen.write_table_json(summary, self.results / regen.JMH_JSON)
        doc = json.loads((self.results / regen.JMH_JSON).read_text())
        self.assertEqual(["path", "engine", "p99", "run_id", "env", "git_sha"], doc["columns"])
        self.assertEqual([1.5, None], [r["p99"] for r in doc["rows"]])
        self.assertEqual(("r2", "aws", "ab"), (doc["run_id"], doc["env"], doc["git_sha"]))

    def add_full_run(self):
        """As bench.py saves it: paths, a median, a smaller sample and combinations left out."""
        self.raw.mkdir(parents=True)
        median = measurement("custom", 200000, 50000.0, path="approx") | {"mode": "sample"}
        median["primaryMetric"]["scorePercentiles"] = {"50.0": 30000.0}
        rows = [
            measurement("custom", 200000, 10000.0, path="typo"),
            measurement("custom", 200000, 60000.0, path="approx"),
            median,
            measurement("custom", 200000, 400000.0, path="full"),
            measurement("naive", 1000000, 9e6, path="exact"),
        ]
        case = {"engine": "custom", "brands": 200000, "actual_brands": 200000, "sample": 1000, "unit": "names"}
        cases = [case | {"path": p} for p in ("typo", "approx")] + [
            case | {"path": "full", "sample": 2048, "unit": "entries"},
            {"path": "exact", "engine": "naive", "brands": 1000000, "actual_brands": 819602, "sample": 100, "unit": "names"},
        ]
        skipped = [
            {"path": "approx", "engine": "naive", "brands": 1000, "reason": "the engine has no approximate matches"},
            {"path": "exact", "engine": "ahocorasick", "brands": 1000000, "reason": "does not fit into memory"},
        ]
        (self.raw / f"{RUN_ID}.json").write_text(json.dumps(rows))
        (self.raw / f"{RUN_ID}.env.json").write_text(json.dumps(ORIGIN | {"cases": cases, "skipped": skipped}))

    def rows(self, name: str) -> list:
        with (self.results / name).open(newline="") as f:
            return list(csv.DictReader(f))

    def test_a_run_with_paths_says_what_was_measured_and_what_was_not(self):
        self.add_full_run()
        regen.regenerate(self.results)
        rows = {(r["path"], r["engine"]): r for r in self.rows(regen.SUMMARY)}
        self.assertEqual(5, len(rows))
        self.assertEqual(("60000.0", "30000.0"), tuple(rows["approx", "custom"][k] for k in ("ns", "median_ns")))
        self.assertEqual(("entry", "2048", "2500"), tuple(rows["full", "custom"][k] for k in ("per", "sample", "per_second")))
        self.assertEqual(("819602", "100"), tuple(rows["exact", "naive"][k] for k in ("actual_brands", "sample")))
        left_out = rows["exact", "ahocorasick"]
        self.assertEqual(("", "not measured: does not fit into memory"), (left_out["ns"], left_out["note"]))
        doc = json.loads((self.results / regen.JMH_JSON).read_text())
        self.assertEqual(["scaling.svg", "paths.svg"], [c["file"] for c in doc["charts"]])
        self.assertIn("up to date", self.check())

    def test_predictions_stand_beside_their_results_also_missed_ones(self):
        self.add_full_run()
        folder = self.results / "raw" / "jol"
        folder.mkdir()
        head = "structure,brands,bytes,compact_headers,run_id,env,git_sha\n"
        sizes = (("brand_index", 250_000_000, "false"), ("brand_index", 1, "true"), ("hashmap_int_array", 700_000_000, "false"))
        lines = [f"{s},200000,{b},{c},{','.join(ORIGIN.values())}\n" for s, b, c in sizes]
        (folder / f"{RUN_ID}.csv").write_text(head + "".join(lines))
        self.assertIn(regen.PREDICTIONS, regen.regenerate(self.results))
        results = {r["prediction"]: (r["measured"], r["result"]) for r in self.rows(regen.PREDICTIONS)}
        self.assertEqual(("100,000 names/s", "met"), results["Index, exact and typo matches, 200,000 brands, one core"])
        self.assertEqual(("30 µs", "met"), results["Index with approximate matches, 200,000 brands, median"])
        self.assertEqual(("250 MB", "missed"), results["Memory of the index, 200,000 brands"])
        self.assertEqual(("700 MB", "met"), results["Memory of a HashMap<String,int[]> with the same keys"])
        self.assertEqual(("", "not measured yet"), results["Naive search, exact matches, 200,000 brands"])

    def test_raw_tables_and_texts_need_their_origin_too(self):
        folder = self.results / "raw" / "jfr"
        folder.mkdir(parents=True)
        table = folder / f"fix_{RUN_ID}.csv"
        text = folder / f"{RUN_ID}-gc-pauses.txt"
        good = "site,bytes_before,bytes_after,run_id,env,git_sha\nA.b,2,1," + ",".join(ORIGIN.values()) + "\n"
        head = ", ".join(f"{k}: {v}" for k, v in ORIGIN.items()) + "\n"
        table.write_text(good)
        text.write_text(head)
        regen.regenerate(self.results)
        self.assertIn("up to date", self.check())
        table.write_text(good.replace("local", "laptop"))
        with self.assertRaisesRegex(SystemExit, "laptop"):
            self.check()
        table.write_text(good)
        text.write_text("GC pauses\n")
        with self.assertRaisesRegex(SystemExit, "gc-pauses"):
            self.check()

    def test_fails_on_a_published_file_without_raw_outputs(self):
        self.add_raw()
        regen.regenerate(self.results)
        (self.results / "headline.json").write_text("{}")
        with self.assertRaisesRegex(SystemExit, "not made from raw outputs: headline.json"):
            self.check()

    def test_fails_on_an_env_file_without_its_raw_output(self):
        self.add_raw()
        (self.raw / f"{RUN_ID}.json").unlink()
        with self.assertRaises(SystemExit):
            self.check()


if __name__ == "__main__":
    unittest.main()
