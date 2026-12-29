"""Unit tests for HarnessDG V2.0 Python SDK & planner."""
import hashlib
import json
import sys
import tarfile
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

SDK_ROOT = Path(__file__).resolve().parent.parent / "sdk"
sys.path.insert(0, str(SDK_ROOT))

from harnessdg_sdk.client import make_pkce_pair  # noqa: E402
from harnessdg_sdk.transfer import build_plan, verify_receipt_dir  # noqa: E402


class SdkTest(unittest.TestCase):
    def test_pkce_s256_pair(self):
        verifier, challenge = make_pkce_pair()
        self.assertGreaterEqual(len(verifier), 43)
        self.assertGreaterEqual(len(challenge), 43)
        self.assertNotEqual(verifier, challenge)

    def test_auto_pack_500_small_files_and_direct_large_file(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp) / "src"
            stage = Path(tmp) / "stage"
            root.mkdir()
            for i in range(505):
                (root / f"img_{i:04d}.png").write_bytes(b"png" + str(i).encode())
            plan = build_plan(root, strategy="auto", staging_dir=stage)
            self.assertFalse(plan.errors)
            self.assertEqual(len(plan.entries), 505)
            packs = [o for o in plan.objects if o.kind == "PACK"]
            self.assertEqual(len(packs), 1)
            self.assertTrue(packs[0].local_file.is_file())
            with tarfile.open(packs[0].local_file, "r") as tf:
                self.assertEqual(len(tf.getmembers()), 505)

    def test_excludes_hdg_env_and_detects_empty_and_case_conflict(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / ".env").write_text("secret=1")
            (root / ".hdg").mkdir()
            (root / ".hdg" / "receipt.json").write_text("{}")
            (root / "empty.txt").write_bytes(b"")
            (root / "a.txt").write_text("1")
            (root / "A.txt").write_text("2")
            plan = build_plan(root)
            codes = {e["code"] for e in plan.errors}
            self.assertIn("EMPTY_FILE", codes)
            self.assertIn("CASE_CONFLICT", codes)
            self.assertIn(".env", plan.excluded)
            self.assertIn(".hdg/receipt.json", plan.excluded)

    def test_offline_receipt_verify_detects_tamper(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            data = b"immutable-content"
            (root / "file.bin").write_bytes(data)
            sha = hashlib.sha256(data).hexdigest()
            (root / ".hdg").mkdir()
            (root / ".hdg" / "receipt.json").write_text(json.dumps({
                "version": "v1",
                "files": [{"path": "file.bin", "bytes": len(data), "sha256": sha}],
            }))
            ok = verify_receipt_dir(root)
            self.assertTrue(ok["ok"])
            self.assertEqual(ok["verified"], 1)

            (root / "file.bin").write_bytes(b"tampered!-content")
            bad = verify_receipt_dir(root)
            self.assertFalse(bad["ok"])
            self.assertEqual(len(bad["mismatched"]), 1)

    def test_v21_ai_methods_and_cli_help(self):
        import harnessdg_sdk
        from harnessdg_sdk.client import Client
        self.assertEqual(harnessdg_sdk.__version__, "2.3.0")
        for method in [
            "dict_options", "suggest_slug", "create_dataset",
            "ai_context", "ai_catalog", "ai_profile", "ai_query", "lineage",
            "governance_providers", "list_governance_jobs", "create_governance_job",
            "run_governance_job", "complete_governance_job", "preview_governance_job",
            "update_governance_job", "clone_governance_job", "cancel_governance_job",
            "delete_governance_job", "distill_skill",
            "etl_catalog", "etl_inspect", "etl_plan", "etl_preview",
            "llm_status", "test_llm", "generate_readme",
            "list_master_models", "get_master_model", "create_master_model",
            "fork_master_model", "publish_master_model_version",
            "list_skills", "get_skill", "create_skill", "clone_skill", "export_skill",
        ]:
            self.assertTrue(callable(getattr(Client, method)), f"missing SDK method {method}")

    def test_list_skills_builds_query_without_name_error(self):
        from harnessdg_sdk.client import Client
        c = Client("http://127.0.0.1:1", workspace_id=1)
        captured = {}
        def fake_json(method, path, body=None, headers=None):
            captured["method"] = method
            captured["path"] = path
            return []
        c.json = fake_json
        res = c.list_skills(q="clean", mode="DERIVED_DATASET", scope="all")
        self.assertEqual(res, [])
        self.assertEqual(captured["method"], "GET")
        self.assertIn("q=clean", captured["path"])
        self.assertIn("mode=DERIVED_DATASET", captured["path"])
        self.assertIn("scope=all", captured["path"])

    def test_cli_ai_accepts_trailing_workspace_and_json_flags(self):
        from unittest.mock import MagicMock, patch
        from harnessdg_sdk import cli
        fake_client = MagicMock()
        fake_client.ai_context.return_value = {"platform": "HarnessDG", "version": "2.3.0", "datasets_summary": {"total_datasets": 1}, "dictionaries": {}}
        fake_client.ai_query.return_value = {"rows": [], "total_matched": 0}
        fake_client.governance_providers.return_value = [{"key": "p", "display_name": "P", "supported_job_types": ["DERIVED_DATASET"]}]
        with patch.object(cli.Client, "from_profile", return_value=fake_client) as fp, patch("builtins.print"):
            for argv in [
                ["ai", "context", "--workspace", "default", "--json"],
                ["ai", "query", "ds", "--workspace", "default", "--filters", "[]", "--json"],
                ["ai", "governance", "providers", "--workspace", "default"],
                ["--json", "ai", "--workspace", "default", "context"],
            ]:
                with self.assertRaises(SystemExit) as cm:
                    cli.main(argv)
                self.assertEqual(cm.exception.code, 0, f"failed argv={argv}")
                fp.assert_called_with("default")


if __name__ == "__main__":
    unittest.main()
