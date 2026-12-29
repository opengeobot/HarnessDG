"""HarnessDG V2.0 HTTP Client (pure Python stdlib, PKCE auth, resumable upload/download)."""
from __future__ import annotations

import base64
from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import json
import os
import random
import re
import secrets
import tempfile
import time
from pathlib import Path
from typing import Dict, List, Optional
from urllib import error, parse, request

from .transfer import TransferPlan, build_plan, sha256_file, verify_receipt_dir

EXIT_OK = 0
EXIT_PREFLIGHT = 2
EXIT_AUTH = 3
EXIT_CONFLICT = 4
EXIT_INTERRUPTED = 5
EXIT_INGEST = 6


class ApiException(RuntimeError):
    def __init__(self, status: int, code: str, message: str, request_id: str = "", retryable: bool = False):
        super().__init__(message)
        self.status = status
        self.code = code
        self.request_id = request_id
        self.retryable = retryable

    def exit_code(self) -> int:
        if self.status in (401, 403):
            return EXIT_AUTH
        if self.status == 409:
            return EXIT_CONFLICT
        if self.status in (429, 503):
            return EXIT_INTERRUPTED
        return EXIT_PREFLIGHT


def make_pkce_pair() -> tuple[str, str]:
    verifier = base64.urlsafe_b64encode(secrets.token_bytes(32)).decode("ascii").rstrip("=")
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode("ascii")).digest()).decode("ascii").rstrip("=")
    return verifier, challenge


def _config_path() -> Path:
    return Path.home() / ".config" / "harnessdg" / "profile.json"


class Client:
    def __init__(
        self,
        server: str,
        workspace_id: int,
        access_token: str = "",
        refresh_token: str = "",
        timeout: int = 60,
    ):
        self.server = server.rstrip("/")
        self.workspace_id = int(workspace_id)
        self.access_token = access_token
        self.refresh_token = refresh_token
        self.timeout = timeout

    @classmethod
    def from_profile(cls, workspace: Optional[str | int] = None) -> "Client":
        cfg = _config_path()
        if not cfg.is_file():
            raise ApiException(401, "NOT_LOGGED_IN", "尚未登录，请先运行 hdg login")
        data = json.loads(cfg.read_text(encoding="utf-8"))
        ws_id = int(workspace) if isinstance(workspace, int) or (isinstance(workspace, str) and workspace.isdigit()) else int(data["workspace_id"])
        return cls(
            server=data["server"],
            workspace_id=ws_id,
            access_token=data.get("access_token", ""),
            refresh_token=data.get("refresh_token", ""),
        )

    def save_profile(self, username: str = "", workspace_code: str = "") -> None:
        cfg = _config_path()
        cfg.parent.mkdir(parents=True, exist_ok=True)
        cfg.write_text(json.dumps({
            "server": self.server,
            "workspace_id": self.workspace_id,
            "workspace_code": workspace_code,
            "username": username,
            "access_token": self.access_token,
            "refresh_token": self.refresh_token,
        }, indent=2), encoding="utf-8")
        try:
            os.chmod(cfg, 0o600)
        except OSError:
            pass

    @staticmethod
    def clear_profile() -> None:
        cfg = _config_path()
        if cfg.exists():
            cfg.unlink()

    def _ws(self, path: str) -> str:
        return f"/api/v2/workspaces/{self.workspace_id}{path}"

    def _ws_v3(self, path: str) -> str:
        return f"/api/v3/workspaces/{self.workspace_id}{path}"

    def request_raw(
        self,
        method: str,
        path: str,
        body: Optional[bytes | dict] = None,
        headers: Optional[Dict[str, str]] = None,
        allow_refresh: bool = True,
        max_retries: int = 0,
    ) -> tuple[int, bytes, dict]:
        url = self.server + path
        hdrs = dict(headers or {})
        if self.access_token:
            hdrs["Authorization"] = f"Bearer {self.access_token}"
        data: Optional[bytes]
        if isinstance(body, (dict, list)):
            data = json.dumps(body).encode("utf-8")
            hdrs.setdefault("Content-Type", "application/json")
        else:
            data = body

        idempotent = method.upper() in ("GET", "HEAD", "OPTIONS") or max_retries > 0
        retries = max_retries if idempotent else 0
        attempt = 0
        while True:
            req = request.Request(url, data=data, headers=hdrs, method=method)
            try:
                with request.urlopen(req, timeout=self.timeout) as resp:
                    return resp.status, resp.read(), dict(resp.headers.items())
            except error.HTTPError as exc:
                raw = exc.read()
                if exc.code == 401 and allow_refresh and self.refresh_token and "/oauth/" not in path:
                    if self.try_refresh():
                        return self.request_raw(method, path, body=body, headers=headers,
                                                allow_refresh=False, max_retries=retries)
                if exc.code in (429, 502, 503, 504) and attempt < retries:
                    retry_after = exc.headers.get("Retry-After") if exc.headers else None
                    delay = float(retry_after) if retry_after and retry_after.replace(".", "", 1).isdigit() else (0.25 * (2 ** attempt) + random.uniform(0, 0.15))
                    time.sleep(min(delay, 10.0))
                    attempt += 1
                    continue
                try:
                    err = json.loads(raw.decode("utf-8"))
                except Exception:
                    err = {"code": "HTTP_ERROR", "message": raw.decode("utf-8", errors="replace")[:300]}
                raise ApiException(
                    exc.code,
                    str(err.get("code", "HTTP_ERROR")),
                    str(err.get("message", f"HTTP {exc.code}")),
                    str(err.get("request_id", "")),
                    bool(err.get("retryable", False)),
                ) from None
            except (error.URLError, TimeoutError, ConnectionError) as exc:
                if attempt < retries:
                    delay = 0.25 * (2 ** attempt) + random.uniform(0, 0.15)
                    time.sleep(min(delay, 10.0))
                    attempt += 1
                    continue
                raise ApiException(503, "NETWORK_ERROR", f"网络请求失败：{exc}", retryable=True) from None

    def stream_download_to_file(
        self,
        path: str,
        tmp_part: Path,
        expected_bytes: int,
        expected_sha256: str,
        resume: bool = True,
        max_retries: int = 5,
        chunk_size: int = 1024 * 1024,
    ) -> None:
        exp_sha = expected_sha256.strip().lower()
        attempt = 0
        while True:
            start = tmp_part.stat().st_size if (resume and tmp_part.is_file()) else 0
            if start > expected_bytes:
                tmp_part.unlink(missing_ok=True)
                start = 0
            if start == expected_bytes and expected_bytes > 0:
                if sha256_file(tmp_part).lower() == exp_sha:
                    return
                tmp_part.unlink(missing_ok=True)
                start = 0

            hdrs: Dict[str, str] = {}
            if self.access_token:
                hdrs["Authorization"] = f"Bearer {self.access_token}"
            if start > 0 and start < expected_bytes:
                hdrs["Range"] = f"bytes={start}-"

            req = request.Request(self.server + path, headers=hdrs, method="GET")
            try:
                with request.urlopen(req, timeout=self.timeout) as resp:
                    status = resp.status
                    mode = "wb"
                    if status == 206 and start > 0:
                        cr = resp.headers.get("Content-Range", "")
                        m = re.match(r"bytes\s+(\d+)-(\d+)/(\d+|\*)", cr)
                        if not m or int(m.group(1)) != start:
                            raise ApiException(409, "RANGE_MISMATCH", f"服务端返回的 Range 起点不匹配：{cr}")
                        if m.group(3) != "*" and int(m.group(3)) != expected_bytes:
                            raise ApiException(409, "VERSION_CHANGED", "远端文件长度已变化，停止续传")
                        mode = "ab"
                    elif status == 200:
                        mode = "wb"
                    else:
                        raise ApiException(status, "UNEXPECTED_STATUS", f"下载返回异常状态：{status}")

                    with tmp_part.open(mode) as fp:
                        while True:
                            buf = resp.read(chunk_size)
                            if not buf:
                                break
                            fp.write(buf)
                break
            except error.HTTPError as exc:
                if exc.code == 416 and start > 0:
                    tmp_part.unlink(missing_ok=True)
                    if attempt < max_retries:
                        attempt += 1
                        continue
                if exc.code == 401 and self.refresh_token and self.try_refresh():
                    attempt += 1
                    continue
                if exc.code in (429, 502, 503, 504) and attempt < max_retries:
                    delay = 0.25 * (2 ** attempt) + random.uniform(0, 0.15)
                    time.sleep(min(delay, 10.0))
                    attempt += 1
                    continue
                raw = exc.read()
                try:
                    err = json.loads(raw.decode("utf-8"))
                except Exception:
                    err = {"code": "HTTP_ERROR", "message": raw.decode("utf-8", errors="replace")[:300]}
                raise ApiException(exc.code, str(err.get("code", "HTTP_ERROR")),
                                   str(err.get("message", f"HTTP {exc.code}")),
                                   str(err.get("request_id", "")), bool(err.get("retryable", False))) from None
            except (error.URLError, TimeoutError, ConnectionError) as exc:
                if attempt < max_retries:
                    delay = 0.25 * (2 ** attempt) + random.uniform(0, 0.15)
                    time.sleep(min(delay, 10.0))
                    attempt += 1
                    continue
                raise ApiException(503, "NETWORK_ERROR", f"下载中断：{exc}", retryable=True) from None

        if tmp_part.stat().st_size != expected_bytes or sha256_file(tmp_part).lower() != exp_sha:
            raise ApiException(422, "DOWNLOAD_CORRUPTED", f"下载文件校验失败：{tmp_part.name}")

    def json(self, method: str, path: str, body: Optional[dict] = None, headers: Optional[Dict[str, str]] = None):
        _, raw, _ = self.request_raw(method, path, body=body, headers=headers)
        return json.loads(raw.decode("utf-8")) if raw else {}

    def try_refresh(self) -> bool:
        try:
            _, raw, _ = self.request_raw(
                "POST", "/api/v2/oauth/token",
                body={"grant_type": "refresh_token", "refresh_token": self.refresh_token},
                allow_refresh=False,
            )
            tok = json.loads(raw.decode("utf-8"))
            self.access_token = tok["access_token"]
            self.refresh_token = tok["refresh_token"]
            return True
        except ApiException:
            return False

    def me(self) -> dict:
        return self.json("GET", "/api/v2/me")

    def capabilities(self) -> dict:
        return self.json("GET", self._ws("/capabilities"))

    def list_datasets(
        self,
        q: str = "",
        modality: str = "",
        state: str = "",
        sort: str = "updated",
        category: str = "",
        tag: str = "",
        dataset_kind: str = "",
        master_domain: str = "",
    ) -> list:
        qs = parse.urlencode({
            "q": q,
            "modality": modality,
            "state": state,
            "sort": sort,
            "category": category,
            "tag": tag,
            "dataset_kind": dataset_kind,
            "master_domain": master_domain,
        })
        return self.json("GET", self._ws(f"/datasets?{qs}"))

    def dict_options(self, codes: Optional[List[str]] = None) -> dict:
        qs = parse.urlencode({"codes": ",".join(codes)}) if codes else ""
        path = f"/dictionaries/options?{qs}" if qs else "/dictionaries/options"
        return self.json("GET", self._ws(path))

    def suggest_slug(self, category: str = "") -> str:
        qs = parse.urlencode({"category": category}) if category else ""
        path = f"/datasets/suggest-slug?{qs}" if qs else "/datasets/suggest-slug"
        return str(self.json("GET", self._ws(path))["slug"])

    def create_dataset(
        self,
        title: str,
        modality: str = "表格",
        category: str = "",
        task: str = "",
        summary: str = "",
        readme_md: str = "",
        source: str = "实验室仪器采集",
        license: str = "仅限内部科研",
        tags: str = "",
        slug: str = "",
        dataset_kind: str = "RAW",
        master_domain: str = "",
        entity_key_field: str = "",
        schema_version_id: Optional[int] = None,
    ) -> dict:
        return self.json("POST", self._ws("/datasets"), {
            "slug": slug,
            "title": title,
            "modality": modality,
            "category": category,
            "task": task,
            "summary": summary,
            "readme_md": readme_md,
            "source": source,
            "license": license,
            "tags": tags,
            "dataset_kind": dataset_kind,
            "master_domain": master_domain,
            "entity_key_field": entity_key_field,
            "schema_version_id": schema_version_id,
        })

    # --- AI for Science Exploration & Query APIs ---
    def ai_context(self) -> dict:
        return self.json("GET", self._ws("/ai/context"))

    def ai_catalog(
        self,
        q: str = "",
        category: str = "",
        tag: str = "",
        modality: str = "",
        task: str = "",
        dataset_kind: str = "",
        master_domain: str = "",
        state: str = "",
        limit: int = 20,
        offset: int = 0,
    ) -> dict:
        qs = parse.urlencode({
            "q": q,
            "category": category,
            "tag": tag,
            "modality": modality,
            "task": task,
            "dataset_kind": dataset_kind,
            "master_domain": master_domain,
            "state": state,
            "limit": limit,
            "offset": offset,
        })
        return self.json("GET", self._ws(f"/ai/catalog?{qs}"))

    def ai_profile(self, slug_or_id: str | int, revision_id: Optional[int] = None) -> dict:
        did = self.dataset(slug_or_id).id
        qs = f"?revision_id={int(revision_id)}" if revision_id else ""
        return self.json("GET", self._ws(f"/ai/datasets/{did}/profile{qs}"))

    def ai_query(
        self,
        slug_or_id: str | int,
        filters: Optional[List[dict]] = None,
        select: Optional[List[str]] = None,
        search: str = "",
        subset: str = "",
        split: str = "",
        group_by: str = "",
        agg: Optional[dict] = None,
        limit: int = 20,
        offset: int = 0,
        revision_id: Optional[int] = None,
    ) -> dict:
        did = self.dataset(slug_or_id).id
        body: dict = {"limit": limit, "offset": offset}
        if filters:
            body["filters"] = filters
        if select:
            body["select"] = select
        if search:
            body["search"] = search
        if subset:
            body["subset"] = subset
        if split:
            body["split"] = split
        if group_by:
            body["group_by"] = group_by
        if agg:
            body["agg"] = agg
        if revision_id:
            body["revision_id"] = int(revision_id)
        return self.json("POST", self._ws(f"/ai/datasets/{did}/query"), body)

    def lineage(self, slug_or_id: str | int) -> dict:
        did = self.dataset(slug_or_id).id
        return self.json("GET", self._ws(f"/ai/datasets/{did}/lineage"))

    # ---- V3 Branches, Tags, Merge Requests, Quality, ACL, Share Views, Tokens & Contrib ----

    def list_branches(self, slug_or_id: str | int) -> list:
        did = self.dataset(slug_or_id).id
        return self.json("GET", self._ws_v3(f"/datasets/{did}/branches"))

    def create_branch(self, slug_or_id: str | int, name: str, from_revision_id: Optional[int] = None,
                      is_protected: bool = False, create_draft: bool = True) -> dict:
        did = self.dataset(slug_or_id).id
        body: Dict[str, object] = {"name": name, "is_protected": is_protected, "create_draft": create_draft}
        if from_revision_id is not None:
            body["from_revision_id"] = from_revision_id
        return self.json("POST", self._ws_v3(f"/datasets/{did}/branches"), body)

    def fast_publish_branch(self, slug_or_id: str | int, branch_id: int, revision_id: int) -> dict:
        did = self.dataset(slug_or_id).id
        return self.json("POST", self._ws_v3(f"/datasets/{did}/branches/{branch_id}/revisions/{revision_id}/fast-publish"))

    def list_tags(self, slug_or_id: str | int) -> list:
        did = self.dataset(slug_or_id).id
        return self.json("GET", self._ws_v3(f"/datasets/{did}/tags"))

    def create_tag(self, slug_or_id: str | int, name: str, revision_id: int, note: str = "") -> dict:
        did = self.dataset(slug_or_id).id
        return self.json("POST", self._ws_v3(f"/datasets/{did}/tags"), {"name": name, "revision_id": revision_id, "note": note})

    def list_merge_requests(self, slug_or_id: str | int, state: str = "") -> list:
        did = self.dataset(slug_or_id).id
        qs = f"?state={parse.quote(state)}" if state else ""
        return self.json("GET", self._ws_v3(f"/datasets/{did}/merge-requests{qs}"))

    def create_merge_request(self, slug_or_id: str | int, source_branch_id: int,
                             target_branch_id: Optional[int] = None, title: str = "") -> dict:
        did = self.dataset(slug_or_id).id
        body: Dict[str, object] = {"source_branch_id": source_branch_id, "title": title}
        if target_branch_id is not None:
            body["target_branch_id"] = target_branch_id
        return self.json("POST", self._ws_v3(f"/datasets/{did}/merge-requests"), body)

    def approve_merge_request(self, slug_or_id: str | int, mr_id: int) -> dict:
        did = self.dataset(slug_or_id).id
        return self.json("POST", self._ws_v3(f"/datasets/{did}/merge-requests/{mr_id}/approve"))

    def merge_merge_request(self, slug_or_id: str | int, mr_id: int) -> dict:
        did = self.dataset(slug_or_id).id
        return self.json("POST", self._ws_v3(f"/datasets/{did}/merge-requests/{mr_id}/merge"))

    def quality_report(self, slug_or_id: str | int, revision_id: int) -> dict:
        did = self.dataset(slug_or_id).id
        return self.json("GET", self._ws_v3(f"/datasets/{did}/revisions/{revision_id}/quality/report"))

    def evaluate_quality(self, slug_or_id: str | int, revision_id: int) -> dict:
        did = self.dataset(slug_or_id).id
        return self.json("POST", self._ws_v3(f"/datasets/{did}/revisions/{revision_id}/quality/evaluate"))

    def waive_quality_warning(self, slug_or_id: str | int, revision_id: int, rule_code: str, reason: str,
                              scope_key: str = "*") -> dict:
        did = self.dataset(slug_or_id).id
        return self.json("POST", self._ws_v3(f"/datasets/{did}/revisions/{revision_id}/quality/waivers"), {
            "rule_code": rule_code, "severity": "WARNING", "reason": reason, "scope_key": scope_key,
        })

    def lineage_v3(self, slug_or_id: str | int, depth: int = 5) -> dict:
        did = self.dataset(slug_or_id).id
        return self.json("GET", self._ws_v3(f"/datasets/{did}/lineage?depth={depth}"))

    def rerun_governance_with_latest(self, job_id: str) -> dict:
        return self.json("POST", self._ws_v3(f"/ai/governance/jobs/{job_id}/rerun-with-latest"))

    def list_share_views(self, slug_or_id: str | int) -> list:
        did = self.dataset(slug_or_id).id
        return self.json("GET", self._ws_v3(f"/datasets/{did}/share-views"))

    def create_share_view(self, slug_or_id: str | int, payload: dict) -> dict:
        did = self.dataset(slug_or_id).id
        return self.json("POST", self._ws_v3(f"/datasets/{did}/share-views"), payload)

    def revoke_share_view(self, slug_or_id: str | int, sv_id: int) -> dict:
        did = self.dataset(slug_or_id).id
        return self.json("POST", self._ws_v3(f"/datasets/{did}/share-views/{sv_id}/revoke"))

    def list_tokens(self, token_type: str = "") -> list:
        qs = f"?token_type={parse.quote(token_type)}" if token_type else ""
        return self.json("GET", self._ws_v3(f"/tokens{qs}"))

    def create_token(self, payload: dict) -> dict:
        return self.json("POST", self._ws_v3("/tokens"), payload)

    def revoke_token(self, token_id: int) -> dict:
        return self.json("POST", self._ws_v3(f"/tokens/{token_id}/revoke"))

    def share_query(self, share_id: str, share_token: str, body: Optional[dict] = None,
                    passcode: str = "", user_token: str = "") -> dict:
        hdrs: Dict[str, str] = {"Authorization": f"Bearer {share_token}"}
        if passcode:
            hdrs["X-Share-Passcode"] = passcode
        if user_token:
            hdrs["X-User-Authorization"] = f"Bearer {user_token}"
        _, raw, _ = self.request_raw("POST", f"/api/v3/shares/{share_id}/query", body=body or {}, headers=hdrs, allow_refresh=False)
        return json.loads(raw.decode("utf-8"))

    def share_accept_dua(self, share_id: str, share_token: str, passcode: str = "", user_token: str = "") -> dict:
        hdrs: Dict[str, str] = {"Authorization": f"Bearer {share_token}"}
        if passcode:
            hdrs["X-Share-Passcode"] = passcode
        if user_token:
            hdrs["X-User-Authorization"] = f"Bearer {user_token}"
        _, raw, _ = self.request_raw("POST", f"/api/v3/shares/{share_id}/accept-dua", body={}, headers=hdrs, allow_refresh=False)
        return json.loads(raw.decode("utf-8"))

    def contrib_create_session(self, contrib_token: str, title: str = "", note: str = "") -> dict:
        hdrs = {"Authorization": f"Bearer {contrib_token}"}
        _, raw, _ = self.request_raw("POST", "/api/v3/contrib/sessions", body={"title": title, "note": note}, headers=hdrs, allow_refresh=False)
        return json.loads(raw.decode("utf-8"))

    def search_v3(self, q: str = "", modality: str = "", category: str = "", dataset_kind: str = "",
                  limit: int = 20, offset: int = 0) -> dict:
        return self.json("POST", self._ws_v3("/search"), {
            "q": q, "modality": modality, "category": category,
            "dataset_kind": dataset_kind, "limit": limit, "offset": offset,
        })

    def stream_batches(self, slug_or_id: str | int, ref: str = "main", num_shards: int = 1,
                       shard_id: int = 0, cursor: int = 0, batch_size: int = 256,
                       seed: int = 0, epoch: int = 0) -> dict:
        did = slug_or_id if isinstance(slug_or_id, int) else self.dataset(slug_or_id).id
        return self.json("POST", self._ws_v3(f"/datasets/{did}/refs/{parse.quote(str(ref), safe='')}/stream-batches"), {
            "num_shards": num_shards, "shard_id": shard_id, "cursor": cursor,
            "batch_size": batch_size, "seed": seed, "epoch": epoch,
        })

    def mcp_call(self, payload: dict) -> tuple[int, dict]:
        status, raw, _ = self.request_raw(
            "POST", "/api/v3/mcp", body=payload,
            headers={"MCP-Protocol-Version": "2025-11-25"},
            allow_refresh=False,
        )
        return status, (json.loads(raw.decode("utf-8")) if raw else {})

    # --- AI Data Governance Extension APIs ---
    def governance_providers(self) -> list:
        return self.json("GET", self._ws("/ai/governance/providers"))

    def list_governance_jobs(self) -> list:
        return self.json("GET", self._ws("/ai/governance/jobs"))

    def create_governance_job(self, payload: dict) -> dict:
        return self.json("POST", self._ws("/ai/governance/jobs"), payload)

    def run_governance_job(self, job_id: str) -> dict:
        return self.json("POST", self._ws(f"/ai/governance/jobs/{job_id}/run"))

    def complete_governance_job(self, job_id: str, state: str = "SUCCEEDED", result_summary: Optional[dict] = None,
                                readme_md: str = "", error_message: str = "") -> dict:
        return self.json("POST", self._ws(f"/ai/governance/jobs/{job_id}/callback"), {
            "state": state,
            "result_summary": result_summary or {},
            "readme_md": readme_md,
            "error_message": error_message,
        })

    def update_governance_job(self, job_id: str, payload: dict) -> dict:
        return self.json("PATCH", self._ws(f"/ai/governance/jobs/{job_id}"), payload)

    def clone_governance_job(self, job_id: str, name: Optional[str] = None, auto_run: bool = False) -> dict:
        body: dict = {"auto_run": auto_run}
        if name:
            body["name"] = name
        return self.json("POST", self._ws(f"/ai/governance/jobs/{job_id}/clone"), body)

    def cancel_governance_job(self, job_id: str) -> dict:
        return self.json("POST", self._ws(f"/ai/governance/jobs/{job_id}/cancel"))

    def delete_governance_job(self, job_id: str) -> dict:
        return self.json("DELETE", self._ws(f"/ai/governance/jobs/{job_id}"))

    def distill_skill(self, job_id: str, payload: Optional[dict] = None) -> dict:
        return self.json("POST", self._ws(f"/ai/governance/jobs/{job_id}/distill-skill"), payload or {})

    def preview_governance_job(self, job_id: str) -> dict:
        return self.json("POST", self._ws(f"/ai/governance/jobs/{job_id}/preview"))

    # --- V2.3 AI-Assisted Multimodal ETL Studio APIs ---
    def etl_catalog(self) -> dict:
        return self.json("GET", self._ws("/ai/etl/catalog"))

    def etl_inspect(self, source_inputs: list) -> dict:
        return self.json("POST", self._ws("/ai/etl/inspect"), {"source_inputs": source_inputs})

    def etl_plan(self, source_inputs: list, user_goal: str = "", job_type: str = "DERIVED_DATASET",
                 recipe_key: str = "", current_steps: Optional[list] = None,
                 master_model_version_id: Optional[int] = None, skill_id: Optional[int] = None) -> dict:
        body: dict = {
            "source_inputs": source_inputs,
            "user_goal": user_goal,
            "job_type": job_type,
            "recipe_key": recipe_key,
            "current_steps": current_steps or [],
        }
        if master_model_version_id is not None:
            body["master_model_version_id"] = master_model_version_id
        if skill_id is not None:
            body["skill_id"] = skill_id
        return self.json("POST", self._ws("/ai/etl/plan"), body)

    def etl_preview(self, source_inputs: list, etl_steps: list,
                    master_model_version_id: Optional[int] = None) -> dict:
        body: dict = {"source_inputs": source_inputs, "etl_steps": etl_steps}
        if master_model_version_id is not None:
            body["master_model_version_id"] = master_model_version_id
        return self.json("POST", self._ws("/ai/etl/preview"), body)

    # --- V2.2 LLM, Master Data Models (MDM) & Governance SKILL APIs ---
    def llm_status(self) -> dict:
        return self.json("GET", self._ws("/ai/llm/status"))

    def test_llm(self) -> dict:
        return self.json("POST", self._ws("/ai/llm/test"))

    def generate_readme(self, dataset_id: int, revision_id: int, focus_prompt: str = "") -> dict:
        return self.json("POST", self._ws(f"/datasets/{dataset_id}/revisions/{revision_id}/generate-readme"),
                         {"focus_prompt": focus_prompt})

    def list_master_models(self) -> list:
        return self.json("GET", self._ws("/ai/master-models"))

    def get_master_model(self, model_id: int) -> dict:
        return self.json("GET", self._ws(f"/ai/master-models/{model_id}"))

    def create_master_model(self, payload: dict) -> dict:
        return self.json("POST", self._ws("/ai/master-models"), payload)

    def fork_master_model(self, model_id: int, base_version_id: Optional[int] = None, change_note: str = "") -> dict:
        body: dict = {"change_note": change_note}
        if base_version_id is not None:
            body["base_version_id"] = base_version_id
        return self.json("POST", self._ws(f"/ai/master-models/{model_id}/fork"), body)

    def publish_master_model_version(self, model_id: int, version_id: int, change_note: str = "") -> dict:
        return self.json("POST", self._ws(f"/ai/master-models/{model_id}/versions/{version_id}/publish"),
                         {"change_note": change_note})

    def list_skills(self, q: str = "", mode: str = "", scope: str = "all") -> list:
        params = parse.urlencode({"q": q, "mode": mode, "scope": scope})
        return self.json("GET", self._ws(f"/ai/skills?{params}"))

    def get_skill(self, skill_id: int) -> dict:
        return self.json("GET", self._ws(f"/ai/skills/{skill_id}"))

    def create_skill(self, payload: dict) -> dict:
        return self.json("POST", self._ws("/ai/skills"), payload)

    def clone_skill(self, skill_id: int, payload: Optional[dict] = None) -> dict:
        return self.json("POST", self._ws(f"/ai/skills/{skill_id}/clone"), payload or {})

    def export_skill(self, skill_id: int) -> str:
        _, raw, _ = self.request_raw("GET", self._ws(f"/ai/skills/{skill_id}/export"))
        return raw.decode("utf-8")

    def dataset(self, slug_or_id: str | int) -> "DatasetRef":
        if isinstance(slug_or_id, int) or (isinstance(slug_or_id, str) and slug_or_id.isdigit()):
            did = int(slug_or_id)
        else:
            items = self.list_datasets(q=slug_or_id)
            match = next((d for d in items if d.get("slug") == slug_or_id), None)
            if not match:
                raise ApiException(404, "NOT_FOUND", f"找不到数据集：{slug_or_id}")
            did = int(match["dataset_id"])
        return DatasetRef(self, did)

    def logout(self) -> None:
        if self.refresh_token or self.access_token:
            try:
                self.json("POST", "/api/v2/oauth/revoke", {"token": self.refresh_token or self.access_token})
            except ApiException:
                pass
        self.clear_profile()


class DatasetRef:
    def __init__(self, client: Client, dataset_id: int):
        self.client = client
        self.id = dataset_id

    def detail(self) -> dict:
        return self.client.json("GET", self.client._ws(f"/datasets/{self.id}"))

    def versions(self) -> list:
        return self.detail()["versions"]

    def fork(self, base: Optional[str | int] = None, note: str = "") -> "DraftRef":
        vers = self.versions()
        existing = next((v for v in vers if v["state"] == "DRAFT"), None)
        if existing:
            return DraftRef(self.client, self.id, int(existing["id"]))
        if base is None:
            src = next((v for v in vers if v["state"] == "PUBLISHED"), None)
        else:
            bnum = int(str(base).lstrip("vV"))
            src = next((v for v in vers if v["number"] == bnum), None)
        if not src:
            raise ApiException(404, "NOT_FOUND", f"找不到可派生的源版本：{base}")
        res = self.client.json("POST", self.client._ws(f"/datasets/{self.id}/revisions/{src['id']}/fork"), {"note": note})
        return DraftRef(self.client, self.id, int(res["id"]))

    def snapshot(self, version: Optional[str | int] = None) -> "SnapshotRef":
        vers = self.versions()
        if version is None:
            target = next((v for v in vers if v["state"] == "PUBLISHED"), None)
        else:
            vnum = int(str(version).lstrip("vV"))
            target = next((v for v in vers if v["number"] == vnum), None)
        if not target:
            raise ApiException(404, "NOT_FOUND", f"找不到版本：{version}")
        return SnapshotRef(self.client, self.id, int(target["id"]), int(target["number"]))


class DraftRef:
    def __init__(self, client: Client, dataset_id: int, revision_id: int):
        self.client = client
        self.dataset_id = dataset_id
        self.revision_id = revision_id

    def spec(self) -> dict:
        return self.client.json("GET", self.client._ws(f"/datasets/{self.dataset_id}/revisions/{self.revision_id}/spec"))

    def plan(self, local_dir: str | Path, mode: str = "append", strategy: str = "auto",
             subset: str = "default", split: str = "other", staging_dir: Optional[Path] = None) -> TransferPlan:
        caps = self.client.capabilities()
        return build_plan(local_dir, mode=mode, strategy=strategy, subset=subset, split=split,
                          policy=caps.get("policy"), staging_dir=staging_dir)

    def upload(self, plan: TransferPlan, mode: Optional[str] = None, note: str = "",
               idempotency_key: Optional[str] = None, resume: bool = True) -> "UploadJob":
        plan.raise_for_errors()
        spec_info = self.spec()
        idem = idempotency_key or hashlib.sha256(f"{self.revision_id}:{spec_info['generation']}:{plan.manifest_digest}".encode()).hexdigest()[:32]
        task_resp = self.client.json(
            "POST",
            self.client._ws(f"/datasets/{self.dataset_id}/revisions/{self.revision_id}/transfers"),
            body={
                "expected_generation": spec_info["generation"],
                "mode": mode or plan.mode,
                "strategy": plan.strategy,
                "manifest_digest": plan.manifest_digest,
                "note": note,
            },
            headers={"Idempotency-Key": idem},
        )
        tid = task_resp["task"]["id"]

        # Upload manifest & objects declaration
        obj_payload = [{
            "object_index": o.object_index,
            "kind": o.kind,
            "display_name": o.display_name,
            "total_bytes": o.total_bytes,
            "sha256": o.sha256,
            "part_size": o.part_size,
        } for o in plan.objects]
        entry_payload = [{
            "path": e.rel_path,
            "bytes": e.bytes,
            "sha256": e.sha256,
            "modality": e.modality,
            "subset": e.subset,
            "split": e.split,
            "sample_id": e.sample_id,
            "operation": e.operation,
            "object_index": e.object_index,
            "member_index": e.member_index,
        } for e in plan.entries]

        page_size = 500
        for i in range(0, max(1, len(entry_payload)), page_size):
            self.client.json(
                "PUT",
                self.client._ws(f"/transfers/{tid}/manifest/{i // page_size + 1}"),
                body={"objects": obj_payload if i == 0 else [], "entries": entry_payload[i:i + page_size]},
            )

        pre = self.client.json("POST", self.client._ws(f"/transfers/{tid}/preflight"))
        if pre["state"] == "CONFLICT":
            raise ApiException(409, "PREFLIGHT_CONFLICT", f"服务端预检发现 {pre['conflicts']} 处冲突")

        obj_by_idx = {o["object_index"]: o for o in pre["objects"]}
        max_conc = max(1, min(4, int((pre.get("policy") or {}).get("max_concurrency", 4))))

        def _upload_one_part(po_local: Path, oid: str, pnum: int, offset: int, length: int) -> None:
            with po_local.open("rb") as fp:
                fp.seek(offset)
                chunk = fp.read(length)
            csha = hashlib.sha256(chunk).hexdigest()
            self.client.request_raw(
                "PUT",
                self.client._ws(f"/transfers/{tid}/objects/{oid}/parts/{pnum}"),
                body=chunk,
                headers={
                    "Content-Type": "application/octet-stream",
                    "X-Part-Offset": str(offset),
                    "X-Part-Length": str(length),
                    "X-Part-Sha256": csha,
                },
                max_retries=5,
            )

        for po in plan.objects:
            so = obj_by_idx[po.object_index]
            oid = so["id"]
            confirmed = set()
            if resume:
                parts_info = self.client.json("GET", self.client._ws(f"/transfers/{tid}/objects/{oid}/parts"))
                confirmed = {p["part_number"] for p in parts_info["confirmed_parts"]}
            assert po.local_file is not None
            pending = []
            for pnum in range(1, po.part_count + 1):
                if pnum in confirmed:
                    continue
                offset = (pnum - 1) * po.part_size
                length = min(po.part_size, po.total_bytes - offset)
                pending.append((pnum, offset, length))
            if max_conc == 1 or len(pending) <= 1:
                for pnum, offset, length in pending:
                    _upload_one_part(po.local_file, oid, pnum, offset, length)
            else:
                with ThreadPoolExecutor(max_workers=max_conc) as pool:
                    futs = [pool.submit(_upload_one_part, po.local_file, oid, pnum, offset, length)
                            for pnum, offset, length in pending]
                    for fut in as_completed(futs):
                        fut.result()
            self.client.json("POST", self.client._ws(f"/transfers/{tid}/objects/{oid}/complete"))

        self.client.json("POST", self.client._ws(f"/transfers/{tid}/complete"))
        return UploadJob(self.client, tid)

    def submit(self, expected_generation: Optional[int] = None, note: str = "") -> dict:
        return self.client.json(
            "POST",
            self.client._ws(f"/datasets/{self.dataset_id}/revisions/{self.revision_id}/submit"),
            {"note": note, "expected_generation": expected_generation},
        )


class UploadJob:
    def __init__(self, client: Client, task_id: str):
        self.client = client
        self.id = task_id

    def status(self) -> dict:
        return self.client.json("GET", self.client._ws(f"/transfers/{self.id}"))

    def wait_for_ingest(self, timeout_sec: float = 180.0, poll_sec: float = 0.5) -> dict:
        deadline = time.monotonic() + timeout_sec
        while time.monotonic() < deadline:
            detail = self.status()
            state = detail["task"]["state"]
            if state == "INGESTED":
                return detail["receipt"]
            if state in ("FAILED", "CONFLICT", "CANCELLED", "EXPIRED", "PAUSED"):
                msg = detail["task"].get("error_message") or f"任务进入状态 {state}"
                raise ApiException(422 if state == "FAILED" else 409, state, msg)
            time.sleep(poll_sec)
        raise ApiException(503, "TIMEOUT", "等待入湖登记超时", retryable=True)


class SnapshotRef:
    def __init__(self, client: Client, dataset_id: int, revision_id: int, number: int):
        self.client = client
        self.dataset_id = dataset_id
        self.revision_id = revision_id
        self.version = f"v{number}"
        self.number = number

    def manifest(self, subset: str = "", split: str = "", path: str = "", include_related: bool = False) -> dict:
        qs = parse.urlencode({
            "subset": subset, "split": split, "path": path,
            "includeRelated": "true" if include_related else "false",
        })
        return self.client.json("GET", self.client._ws(f"/datasets/{self.dataset_id}/revisions/{self.revision_id}/manifest?{qs}"))

    def download(self, out_dir: str | Path, subset: str = "", split: str = "", path: str = "",
                 include_related: bool = False, resume: bool = True) -> dict:
        root = Path(out_dir).resolve()
        root.mkdir(parents=True, exist_ok=True)
        man = self.manifest(subset=subset, split=split, path=path, include_related=include_related)
        all_files = list(man["files"])
        if include_related:
            seen_ids = {f["id"] for f in all_files}
            for r in man.get("related", []):
                if r["id"] not in seen_ids:
                    all_files.append(r)

        # Detect same relative path appearing across different (subset, split)
        path_counts: Dict[str, int] = {}
        for f in all_files:
            path_counts[f["path"]] = path_counts.get(f["path"], 0) + 1

        downloaded = skipped = 0
        receipt_files = []
        for f in all_files:
            rel = f["path"]
            if path_counts.get(rel, 0) > 1:
                local_rel = f"{f.get('subset', 'default')}/{f.get('split', 'other')}/{rel}"
            else:
                local_rel = rel
            dest = root / local_rel
            dest.parent.mkdir(parents=True, exist_ok=True)
            exp_sha = f["sha256"].strip().lower()
            exp_bytes = int(f["bytes"])
            if dest.is_file():
                if dest.stat().st_size == exp_bytes and sha256_file(dest).lower() == exp_sha:
                    skipped += 1
                    rec_item = {"path": local_rel, "remote_path": rel, "bytes": exp_bytes, "sha256": exp_sha, "asset_id": f["id"]}
                    receipt_files.append(rec_item)
                    continue
                raise ApiException(409, "LOCAL_FILE_CONFLICT", f"本地文件已存在且摘要不同：{local_rel}")

            tmp_part = dest.with_suffix(dest.suffix + ".part")
            self.client.stream_download_to_file(
                self.client._ws(f"/datasets/{self.dataset_id}/revisions/{self.revision_id}/files/{f['id']}/content"),
                tmp_part,
                exp_bytes,
                exp_sha,
                resume=resume,
            )
            tmp_part.replace(dest)
            downloaded += 1
            receipt_files.append({"path": local_rel, "remote_path": rel, "bytes": exp_bytes, "sha256": exp_sha, "asset_id": f["id"]})

        receipt = {
            "server": self.client.server,
            "workspace_id": self.client.workspace_id,
            "dataset_id": self.dataset_id,
            "revision_id": self.revision_id,
            "version": self.version,
            "manifest_digest": man["revision"].get("manifest_digest", ""),
            "spec_digest": man["revision"].get("spec_digest", ""),
            "filters": {"subset": subset, "split": split, "path": path, "include_related": include_related},
            "files": receipt_files,
        }
        hdg_dir = root / ".hdg"
        hdg_dir.mkdir(exist_ok=True)
        (hdg_dir / "receipt.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2), encoding="utf-8")
        try:
            self.client.json("POST", self.client._ws(f"/datasets/{self.dataset_id}/revisions/{self.revision_id}/client-verify"),
                             {"ok": True, "detail": f"下载校验完成 {len(receipt_files)} 文件（新下 {downloaded}，跳过 {skipped}）"})
        except ApiException:
            pass
        return {"downloaded": downloaded, "skipped": skipped, "total": len(receipt_files), "receipt": receipt}

    @staticmethod
    def verify(local_dir: str | Path) -> dict:
        return verify_receipt_dir(local_dir)

    def iter_batches(self, num_shards: int = 1, shard_id: int = 0, cursor: int = 0,
                     batch_size: int = 256, seed: int = 0, epoch: int = 0):
        cur = cursor
        while True:
            page = self.client.stream_batches(
                self.dataset_id, ref=str(self.revision_id),
                num_shards=num_shards, shard_id=shard_id,
                cursor=cur, batch_size=batch_size, seed=seed, epoch=epoch,
            )
            rows = page.get("rows") or []
            if rows:
                yield rows
            if not page.get("has_more") or not rows:
                break
            cur = int(page.get("next_cursor", cur))

    def to_arrow_batches(self, **kwargs):
        from .train import to_arrow_batches as _to_arrow
        return _to_arrow(lambda: self.iter_batches(**kwargs))

    def to_pytorch_dataset(self, **kwargs):
        from .train import to_pytorch_dataset as _to_pt
        return _to_pt(lambda **kw: self.client.stream_batches(self.dataset_id, ref=str(self.revision_id), **kw), **kwargs)

    def lock(self, path: str | Path = "dataset_lock.json") -> dict:
        from .train import write_dataset_lock
        page = self.client.stream_batches(self.dataset_id, ref=str(self.revision_id), batch_size=1)
        return write_dataset_lock(path, page)
