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
        self.assertEqual(harnessdg_sdk.__version__, "3.0.0")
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

    def test_export_skill_unpacks_tuple_and_returns_utf8(self):
        from harnessdg_sdk.client import Client
        c = Client("http://127.0.0.1:1", workspace_id=1)
        c.request_raw = lambda method, path, **kw: (200, "# SKILL\n中文".encode("utf-8"), {})
        self.assertEqual(c.export_skill(7), "# SKILL\n中文")

    def test_stream_download_handles_206_200_416_and_retry_503(self):
        import io
        from unittest.mock import patch
        from urllib import error
        from harnessdg_sdk.client import Client

        payload = b"0123456789abcdef" * 10
        sha = hashlib.sha256(payload).hexdigest()

        class FakeResp:
            def __init__(self, status, data, headers=None):
                self.status = status
                self._buf = io.BytesIO(data)
                self.headers = headers or {}
            def read(self, n=-1):
                return self._buf.read(n)
            def __enter__(self):
                return self
            def __exit__(self, *args):
                return False

        c = Client("http://127.0.0.1:1", workspace_id=1)
        with TemporaryDirectory() as tmp:
            # 206 resume from byte 10 after transient 503
            part = Path(tmp) / "f.bin.part"
            part.write_bytes(payload[:10])
            calls = {"n": 0}
            def fake_urlopen_206(req, timeout=60):
                calls["n"] += 1
                if calls["n"] == 1:
                    raise error.HTTPError(req.full_url, 503, "busy", {}, io.BytesIO(b""))
                return FakeResp(206, payload[10:], {"Content-Range": f"bytes 10-{len(payload)-1}/{len(payload)}"})
            with patch("harnessdg_sdk.client.request.urlopen", side_effect=fake_urlopen_206), \
                 patch("harnessdg_sdk.client.time.sleep"):
                c.stream_download_to_file("/f", part, len(payload), sha, resume=True)
            self.assertEqual(part.read_bytes(), payload)

            # 416 resets bad .part and redownloads 200
            part2 = Path(tmp) / "g.bin.part"
            part2.write_bytes(b"corrupt-short")
            calls2 = {"n": 0}
            def fake_urlopen_416(req, timeout=60):
                calls2["n"] += 1
                if calls2["n"] == 1:
                    raise error.HTTPError(req.full_url, 416, "range", {}, io.BytesIO(b""))
                return FakeResp(200, payload, {})
            with patch("harnessdg_sdk.client.request.urlopen", side_effect=fake_urlopen_416):
                c.stream_download_to_file("/g", part2, len(payload), sha, resume=True)
            self.assertEqual(part2.read_bytes(), payload)

    def test_download_disambiguates_same_path_across_splits(self):
        from harnessdg_sdk.client import Client, SnapshotRef
        d1 = b"train-bytes"
        d2 = b"val-bytes"
        c = Client("http://127.0.0.1:1", workspace_id=1)
        snap = SnapshotRef(c, 1, 10, 1)
        snap.manifest = lambda **kw: {
            "revision": {"manifest_digest": "m", "spec_digest": "s"},
            "files": [
                {"id": "a1", "path": "data.csv", "subset": "default", "split": "train", "bytes": len(d1), "sha256": hashlib.sha256(d1).hexdigest()},
                {"id": "a2", "path": "data.csv", "subset": "default", "split": "validation", "bytes": len(d2), "sha256": hashlib.sha256(d2).hexdigest()},
            ],
        }
        def fake_stream(path, tmp_part, exp_bytes, exp_sha, resume=True):
            tmp_part.write_bytes(d1 if "a1" in path else d2)
        c.stream_download_to_file = fake_stream
        c.json = lambda *a, **kw: {}
        with TemporaryDirectory() as tmp:
            res = snap.download(tmp)
            self.assertEqual(res["downloaded"], 2)
            self.assertEqual((Path(tmp) / "default/train/data.csv").read_bytes(), d1)
            self.assertEqual((Path(tmp) / "default/validation/data.csv").read_bytes(), d2)
            self.assertTrue(verify_receipt_dir(tmp)["ok"])

    def test_v3_sdk_and_cli_commands_exist(self):
        from harnessdg_sdk.client import Client
        for method in [
            "list_branches", "create_branch", "fast_publish_branch",
            "list_tags", "create_tag",
            "list_merge_requests", "create_merge_request", "approve_merge_request", "merge_merge_request",
            "quality_report", "evaluate_quality", "waive_quality_warning",
            "lineage_v3", "rerun_governance_with_latest",
            "list_share_views", "create_share_view", "revoke_share_view",
            "list_tokens", "create_token", "revoke_token",
            "share_query", "share_accept_dua", "contrib_create_session",
            "search_v3", "stream_batches", "mcp_call",
        ]:
            self.assertTrue(callable(getattr(Client, method)), f"missing V3 SDK method {method}")

    def test_ddp_joint_sharding_zero_dup_zero_miss_and_cursor_resume(self):
        from harnessdg_sdk.train import ShardedDatasetIterable, write_dataset_lock, REPRODUCIBILITY_DISCLAIMER
        all_rows = [{"id": i, "val": f"r{i}"} for i in range(25)]

        def fetch_batch(num_shards, shard_id, cursor, batch_size, seed, epoch):
            shard = [r for idx, r in enumerate(all_rows) if idx % num_shards == shard_id]
            sl = shard[cursor:cursor + batch_size]
            nxt = cursor + len(sl)
            return {"rows": sl, "next_cursor": nxt, "has_more": nxt < len(shard)}

        seen = []
        for rank in range(2):
            for worker in range(2):
                it = ShardedDatasetIterable(fetch_batch, global_rank=rank, world_size=2,
                                            worker_id=worker, num_workers=2, batch_size=3)
                seen.extend([r["id"] for r in it])
        self.assertEqual(len(seen), 25)
        self.assertEqual(set(seen), set(range(25)))

        # Mid-epoch checkpoint & resume
        it1 = ShardedDatasetIterable(fetch_batch, global_rank=0, world_size=2, worker_id=0, num_workers=1, batch_size=2)
        gen = iter(it1)
        head = [next(gen)["id"], next(gen)["id"], next(gen)["id"]]
        ckpt = it1.state_dict()
        it2 = ShardedDatasetIterable(fetch_batch)
        it2.load_state_dict(ckpt)
        tail = [r["id"] for r in it2]
        full = [r["id"] for r in ShardedDatasetIterable(fetch_batch, global_rank=0, world_size=2, worker_id=0, num_workers=1, batch_size=2)]
        self.assertEqual(head + tail, full)

        with TemporaryDirectory() as tmp:
            lock = write_dataset_lock(Path(tmp) / "dataset_lock.json", {
                "dataset_id": 1, "revision_id": 2, "commit_digest": "abc",
            })
            self.assertEqual(lock["commit_digest"], "abc")
            self.assertEqual(lock["reproducibility_disclaimer"], REPRODUCIBILITY_DISCLAIMER)

    def test_hdg_mcp_stdio_bridge(self):
        import io
        from types import SimpleNamespace
        from unittest.mock import patch
        from harnessdg_sdk import cli
        fake_in = io.StringIO(
            json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize"}) + "\n"
            + json.dumps({"jsonrpc": "2.0", "method": "notifications/initialized"}) + "\n"
        )
        fake_out = io.StringIO()
        def fake_mcp_call(self, payload):
            if payload.get("method", "").startswith("notifications/"):
                return 202, {}
            return 200, {"jsonrpc": "2.0", "id": payload["id"], "result": {"protocolVersion": "2025-11-25"}}
        with patch.object(cli.Client, "mcp_call", fake_mcp_call), \
             patch.object(cli.sys, "stdin", fake_in), \
             patch.object(cli.sys, "stdout", fake_out):
            rc = cli.cmd_mcp_bridge(SimpleNamespace(server="http://127.0.0.1:52023", token="hdg_pat_x"))
        self.assertEqual(rc, 0)
        lines = [ln for ln in fake_out.getvalue().splitlines() if ln.strip()]
        self.assertEqual(len(lines), 1)
        self.assertEqual(json.loads(lines[0])["result"]["protocolVersion"], "2025-11-25")


if __name__ == "__main__":
    unittest.main()
