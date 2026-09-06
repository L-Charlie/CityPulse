import json
import sys
import tempfile
import unittest
from pathlib import Path

BENCH_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BENCH_DIR))

import parse_seckill_result


class ParseSeckillResultTest(unittest.TestCase):

    def run_parser(self, mode, stock, requests, accepted, sold_out):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            summary = {
                "metrics": {
                    "http_reqs": {"values": {"count": requests}},
                    "dropped_iterations": {"values": {"count": 0}},
                    "seckill_accepted": {"values": {"count": accepted}},
                    "seckill_sold_out": {"values": {"count": sold_out}},
                    "seckill_accepted_latency": {"values": {"p(99)": 25.0}},
                }
            }
            status = {
                "success": True,
                "data": {
                    "voucherId": 9,
                    "redisStock": stock - accepted,
                    "orderedSetSize": accepted,
                    "databaseOrders": accepted,
                    "databaseDistinctUsers": accepted,
                    "reservationSuccess": accepted,
                    "reservationRollbackOk": 0,
                    "reservationRollbackFailed": 0,
                    "mqSendOk": accepted,
                    "mqSendUncertain": 0,
                    "orderPersisted": accepted,
                    "duplicateConsumed": 0,
                    "orderPersistFailed": 0,
                },
            }
            summary_path = root / "summary.json"
            status_path = root / "status.json"
            output_path = root / "result.json"
            summary_path.write_text(json.dumps(summary), encoding="utf-8")
            status_path.write_text(json.dumps(status), encoding="utf-8")
            argv = [
                "parse_seckill_result.py", "--summary", str(summary_path),
                "--status", str(status_path), "--output", str(output_path),
                "--mode", mode, "--stock", str(stock), "--target-rps", "10",
                "--duration-seconds", "10", "--iterations", str(requests),
                "--drain-seconds", "3",
            ]
            original = sys.argv
            try:
                sys.argv = argv
                parse_seckill_result.main()
            finally:
                sys.argv = original
            return json.loads(output_path.read_text(encoding="utf-8"))

    def test_capacity_pass_requires_every_request_to_be_accepted(self):
        result = self.run_parser("capacity", 120, 100, 100, 0)
        self.assertTrue(result["passed"])

        result = self.run_parser("capacity", 120, 100, 99, 0)
        self.assertFalse(result["passed"])

    def test_finite_run_checks_stock_and_sold_out_counts(self):
        result = self.run_parser("finite", 60, 100, 60, 40)
        self.assertTrue(result["passed"])


if __name__ == "__main__":
    unittest.main()
