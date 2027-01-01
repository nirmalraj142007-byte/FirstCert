"""results-check: passes without raw results, otherwise fails unless the summaries match them."""

import contextlib
import io
import json
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import regen

RUN_ID = "20270101T000000Z-abcdef"


def measurement(engine: str, brands: int, ns: float) -> dict:
    return {
        "params": {"engine": engine, "brands": str(brands)},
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
        path = self.results / "raw" / "failure" / f"node_kill_local_{RUN_ID}.json"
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
        regen.write_jmh_json(summary, self.results / regen.JMH_JSON)
        doc = json.loads((self.results / regen.JMH_JSON).read_text())
        self.assertEqual(["path", "engine", "p99", "run_id", "env", "git_sha"], doc["columns"])
        self.assertEqual([1.5, None], [r["p99"] for r in doc["rows"]])
        self.assertEqual(("r2", "aws", "ab"), (doc["run_id"], doc["env"], doc["git_sha"]))
        self.assertEqual("aws", doc["charts"][0]["env"])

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
