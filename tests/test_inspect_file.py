"""Unit tests for worker/inspect_file.py."""
import json
import subprocess
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parent.parent
WORKER = ROOT / "worker" / "inspect_file.py"
sys.path.insert(0, str(ROOT / "worker"))
import inspect_file  # noqa: E402


class InspectFileTest(unittest.TestCase):
    def run_inspect(self, filename, kind, content):
        with TemporaryDirectory() as tmp:
            src = Path(tmp) / filename
            dst = Path(tmp) / "out.jsonl"
            if isinstance(content, str):
                src.write_text(content, encoding="utf-8")
            else:
                src.write_bytes(content)
            report = inspect_file.inspect(src, kind, dst)
            lines = dst.read_text(encoding="utf-8").splitlines()
            return report, lines

    def run_cli(self, filename, kind, content):
        with TemporaryDirectory() as tmp:
            src = Path(tmp) / filename
            dst = Path(tmp) / "out.jsonl"
            if isinstance(content, str):
                src.write_text(content, encoding="utf-8")
            else:
                src.write_bytes(content)
            proc = subprocess.run(
                [sys.executable, "-I", str(WORKER), str(src), kind, str(dst)],
                capture_output=True, text=True, check=True, timeout=15
            )
            return json.loads(proc.stdout)

    def test_csv_bom_leading_zeros_missing_duplicates_overlap(self):
        data = "\ufeffzip,name,note\n00123,草地,\n00123,草地,\n00456,水体,   \n00789,林地,正常\n"
        report, lines = self.run_inspect("a.csv", "csv", data)
        self.assertEqual(report, {"rows": 4, "missing": 3, "duplicates": 1})
        self.assertEqual(json.loads(lines[0])["zip"], "00123")
        self.assertEqual(json.loads(lines[0])["name"], "草地")

    def test_csv_validation_errors(self):
        cases = [
            ("\n1,2\n", "表头"),
            ("a,   \n1,2\n", "表头"),
            ("k,k\n1,2\n", "表头"),
            ("a,b\n1\n", "列数"),
            ("a,b\n", "没有数据记录"),
            (",".join(f"c{i}" for i in range(201)) + "\n" + ",".join("1" for _ in range(201)) + "\n", "1 至 200"),
            ("a\n" + "x" * 70000 + "\n", "64 KiB"),
        ]
        for content, msg in cases:
            with self.subTest(msg=msg):
                with self.assertRaisesRegex(ValueError, msg):
                    self.run_inspect("bad.csv", "csv", content)

    def test_csv_invalid_utf8_via_cli(self):
        self.assertIn("error", self.run_cli("bad.csv", "csv", b"\xff\xfe"))
        # Python 3.12 csv.reader permits NUL bytes; PG JSONB rejects \u0000 during ingest (covered by acceptance_full.py)
        self.assertEqual(self.run_cli("nul.csv", "csv", b"a,b\n1,x\x00y\n")["rows"], 1)

    def test_csv_exceeds_50000_rows(self):
        body = "id\n" + "".join(f"{i}\n" for i in range(50001))
        with self.assertRaisesRegex(ValueError, "50000"):
            self.run_inspect("many.csv", "csv", body)

    def test_json_array_nested_and_decimal_precision(self):
        raw = (
            '[{"id":1,"meta":{"tags":["a","b"]},"val":12345678901234567890.00000000000000000001},'
            '{"meta":{"tags":["a","b"]},"val":12345678901234567890.00000000000000000001,"id":1}]'
        )
        report, lines = self.run_inspect("a.json", "json", raw)
        self.assertEqual(report, {"rows": 2, "missing": 0, "duplicates": 1})
        self.assertIn("12345678901234567890.00000000000000000001", lines[0])

    def test_json_validation_errors(self):
        cases = [
            ("{}", "对象数组"),
            ("[1]", "1 至 200"),
            ("[]", "没有数据记录"),
            ('[{"a":1,"a":2}]', "重复字段"),
            ('[{"m":{"a":1,"a":2}}]', "重复字段"),
            ('[{"a":1},{"b":1}]', "字段集合不同"),
            ('[{"":1}]', "1 至 200"),
            ('[{"x":NaN}]', None),
            ('[{"x":Infinity}]', None),
            ('[{"x":1e20000}]', "小数超出取值范围"),
        ]
        for content, msg in cases:
            with self.subTest(content=content):
                res = self.run_cli("bad.json", "json", content)
                self.assertIn("error", res)
                if msg:
                    self.assertIn(msg, res["error"])

    def test_jsonl_validation_and_key_order_duplicates(self):
        raw = (
            '\ufeff{"a":1,"b":2,"c":null}\n'
            '{"b":2,"c":null,"a":1}\n'
            '{"a":1,"b":2,"c":""}\n'
            '{"a":1,"b":2,"c":"   "}\n'
            '{"a":1,"b":2,"c":"ok"}\n'
        )
        report, _ = self.run_inspect("a.jsonl", "jsonl", raw)
        self.assertEqual(report, {"rows": 5, "missing": 4, "duplicates": 1})

        bad = '{"a":1}\nnot-json\n'
        res = self.run_cli("bad.jsonl", "jsonl", bad)
        self.assertIn("第 2 行", res["error"])

        dup = '{"a":1,"a":2}\n'
        self.assertIn("第 1 行", self.run_cli("dup.jsonl", "jsonl", dup)["error"])

    def test_structured_size_limit_12mib(self):
        oversized = b'{"x":"a"}\n' * (12 * 1024 * 1024 // 10 + 10)
        res = self.run_cli("big.jsonl", "jsonl", oversized)
        self.assertIn("12 MiB", res["error"])


if __name__ == "__main__":
    unittest.main()
