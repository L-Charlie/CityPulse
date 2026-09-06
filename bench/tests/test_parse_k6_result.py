import csv
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


PROJECT_ROOT = Path(__file__).resolve().parents[2]
PARSER = PROJECT_ROOT / "bench" / "parse_k6_result.py"


class ParseK6ResultTest(unittest.TestCase):
    def parse(self, metrics):
        with tempfile.TemporaryDirectory() as temp_dir:
            temp = Path(temp_dir)
            summary = temp / "summary.json"
            snapshot = temp / "snapshot.json"
            output = temp / "result.csv"
            summary.write_text(json.dumps({"metrics": metrics}), encoding="utf-8")
            snapshot.write_text(json.dumps({"data": {}}), encoding="utf-8")
            subprocess.run(
                [
                    sys.executable,
                    str(PARSER),
                    "--summary", str(summary),
                    "--snapshot", str(snapshot),
                    "--output", str(output),
                    "--label", "test",
                    "--script", "test.js",
                    "--target-rps", "1000",
                    "--repeat", "1",
                    "--duration", "60s",
                ],
                cwd=PROJECT_ROOT,
                check=True,
            )
            with output.open(encoding="utf-8-sig", newline="") as stream:
                return next(csv.DictReader(stream))

    def test_prefers_steady_window_metrics(self):
        row = self.parse({
            "http_reqs": {"values": {"count": 65000}},
            "dropped_iterations": {"values": {"count": 42}},
            "steady_http_reqs": {"values": {"count": 59000}},
            "steady_non_2xx_3xx": {"values": {"count": 3}},
            "steady_http_req_duration": {
                "values": {"med": 2.5, "p(90)": 5, "p(99)": 12, "p(99.9)": 20}
            },
        })

        self.assertEqual("59000", row["requests"])
        self.assertAlmostEqual(983.333333, float(row["actual_qps"]), places=5)
        self.assertEqual("1000", row["dropped_iterations"])
        self.assertEqual("12", row["p99_ms"])
        self.assertEqual("3", row["non_2xx_3xx"])

    def test_keeps_legacy_constant_arrival_metrics(self):
        row = self.parse({
            "http_reqs": {"values": {"count": 59995}},
            "dropped_iterations": {"values": {"count": 5}},
            "non_2xx_3xx": {"values": {"count": 0}},
            "http_req_duration": {
                "values": {"med": 1.5, "p(90)": 3, "p(99)": 7, "p(99.9)": 11}
            },
        })

        self.assertEqual("59995", row["requests"])
        self.assertEqual("5", row["dropped_iterations"])
        self.assertEqual("7", row["p99_ms"])


if __name__ == "__main__":
    unittest.main()
