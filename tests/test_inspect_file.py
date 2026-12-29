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
        self.assertEqual(report["rows"], 4)
        self.assertEqual(report["missing"], 3)
        self.assertEqual(report["duplicates"], 1)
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
        self.assertEqual(report["rows"], 2)
        self.assertEqual(report["missing"], 0)
        self.assertEqual(report["duplicates"], 1)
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
        self.assertEqual(report["rows"], 5)
        self.assertEqual(report["missing"], 4)
        self.assertEqual(report["duplicates"], 1)

        bad = '{"a":1}\nnot-json\n'
        res = self.run_cli("bad.jsonl", "jsonl", bad)
        self.assertIn("第 2 行", res["error"])

        dup = '{"a":1,"a":2}\n'
        self.assertIn("第 1 行", self.run_cli("dup.jsonl", "jsonl", dup)["error"])

    def test_structured_size_limit_12mib(self):
        oversized = b'{"x":"a"}\n' * (12 * 1024 * 1024 // 10 + 10)
        res = self.run_cli("big.jsonl", "jsonl", oversized)
        self.assertIn("12 MiB", res["error"])

    def test_v2_spec_dictionary_validation_and_alias_hint(self):
        spec = {
            "sample_id_field": "sample_id",
            "media_ref_field": "image_path",
            "fields": [
                {"code": "sample_id", "data_type": "string", "required": True, "unique_in_subset": True},
                {"code": "category", "data_type": "string", "required": True, "dict_code": "land_cover"},
                {"code": "confidence", "data_type": "decimal", "required": False, "min_value": 0, "max_value": 1},
            ],
            "dictionaries": {
                "land_cover": {
                    "items": [
                        {"code": "ROAD", "label": "道路用地", "aliases": "公路|马路", "status": "ACTIVE"},
                        {"code": "BARE", "label": "裸地", "aliases": "", "status": "DISABLED"},
                    ]
                }
            }
        }
        with TemporaryDirectory() as tmp:
            src = Path(tmp) / "labels.jsonl"
            dst = Path(tmp) / "out.jsonl"
            links = Path(tmp) / "links.jsonl"
            src.write_text(
                '{"sample_id":"001","category":"ROAD","confidence":0.95,"image_path":"img/1.png"}\n'
                '{"sample_id":"001","category":"BARE","confidence":1.5,"image_path":"img/2.png"}\n'
                '{"sample_id":"003","category":"公路","confidence":null,"image_path":"img/3.png"}\n',
                encoding="utf-8",
            )
            res = inspect_file.inspect_structured(src, "jsonl", dst, spec=spec, links_dest=links)
            codes = {(e["line"], e["field"], e["code"]) for e in res["errors"]}
            self.assertIn((2, "sample_id", "DUPLICATE_KEY"), codes)
            self.assertIn((2, "category", "DICT_DISABLED"), codes)
            self.assertIn((2, "confidence", "OUT_OF_RANGE"), codes)
            self.assertIn((3, "category", "DICT_ALIAS_HINT"), codes)
            self.assertEqual(res["sample_links_count"], 3)

    def test_v2_media_metadata_png_and_wav(self):
        import struct, wave
        with TemporaryDirectory() as tmp:
            png = Path(tmp) / "a.png"
            png.write_bytes(b"\x89PNG\r\n\x1a\n" + struct.pack(">I", 13) + b"IHDR" + struct.pack(">II", 320, 240) + b"\x08\x02\x00\x00\x00")
            meta = inspect_file.inspect_media(png, "image")["metadata"]
            self.assertEqual(meta["width"], 320)
            self.assertEqual(meta["height"], 240)

            wav_p = Path(tmp) / "a.wav"
            with wave.open(str(wav_p), "wb") as w:
                w.setnchannels(1)
                w.setsampwidth(2)
                w.setframerate(16000)
                w.writeframes(b"\x00\x00" * 8000)
            wmeta = inspect_file.inspect_media(wav_p, "audio")["metadata"]
            self.assertEqual(wmeta["sample_rate"], 16000)
            self.assertEqual(wmeta["duration_sec"], 0.5)

            # Extensionless WAV (like CAS / raw object storage keys)
            wav_no_ext = Path(tmp) / "deadbeef-no-suffix"
            wav_no_ext.write_bytes(wav_p.read_bytes())
            wmeta2 = inspect_file.inspect_media(wav_no_ext, "audio")["metadata"]
            self.assertEqual(wmeta2["format"], "wav")
            self.assertEqual(wmeta2["sample_rate"], 16000)
            self.assertEqual(wmeta2["duration_sec"], 0.5)

    def test_v3_gb18030_csv_and_sparse_jsonl_cli(self):
        with TemporaryDirectory() as tmp:
            csv_p = Path(tmp) / "gbk.csv"
            out_p = Path(tmp) / "out.jsonl"
            csv_p.write_bytes("姓名,备注\n陈洪梅,胃电图正常\n".encode("gb18030"))
            res = inspect_file.inspect_structured(csv_p, "csv", out_p)
            self.assertEqual(res["rows"], 1)
            self.assertEqual(res.get("encoding"), "gb18030")
            parsed = json.loads(out_p.read_text(encoding="utf-8").strip())
            self.assertEqual(parsed["姓名"], "陈洪梅")

            sparse_p = Path(tmp) / "sparse.jsonl"
            sparse_out = Path(tmp) / "sparse_out.jsonl"
            sparse_p.write_text('{"a":1}\n{"a":2,"b":"hi"}\n', encoding="utf-8")
            proc = subprocess.run(
                [sys.executable, "-I", str(WORKER), "--mode", "structured", "--input", str(sparse_p),
                 "--kind", "jsonl", "--out", str(sparse_out), "--allow-sparse"],
                capture_output=True, text=True, check=True, timeout=15
            )
            sres = json.loads(proc.stdout)
            self.assertEqual(sres["rows"], 2)


if __name__ == "__main__":
    unittest.main()
