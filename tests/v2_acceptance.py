#!/usr/bin/env python3
"""HarnessDG V2.0 end-to-end acceptance & §23 performance suite.

Targets an ISOLATED test backend (never run against production data!).
Environment variables required:
  DG_TEST_URL        e.g. http://127.0.0.1:18182
  DG_ADMIN_USER      bootstrap platform admin username
  DG_ADMIN_PASSWORD  bootstrap platform admin password
  DG_PG_CONTAINER    optional docker container name for perf bulk seed
"""
from __future__ import annotations

import base64
import concurrent.futures
import hashlib
import http.cookiejar
import io
import json
import os
import random
import secrets
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "sdk"))

from harnessdg_sdk import Client, verify_receipt_dir  # noqa: E402
from harnessdg_sdk.client import make_pkce_pair  # noqa: E402


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()

BASE = os.environ.get("DG_TEST_URL", "http://127.0.0.1:18182").rstrip("/")
ADMIN_USER = os.environ["DG_ADMIN_USER"]
ADMIN_PW = os.environ["DG_ADMIN_PASSWORD"]
PG_CONTAINER = os.environ.get("DG_PG_CONTAINER", "harnessdg-v2-test-pg")

PASS_LOG: list[str] = []


def ok(label: str, detail: str = "") -> None:
    msg = f"[PASS] {label}" + (f" — {detail}" if detail else "")
    print(msg, flush=True)
    PASS_LOG.append(msg)


def rand_pw() -> str:
    return "P@" + secrets.token_hex(8) + "9x"


class Session:
    """Thin cookie+CSRF or Bearer HTTP client over stdlib urllib."""

    def __init__(self, base: str = BASE, bearer: str | None = None):
        self.base = base.rstrip("/")
        self.bearer = bearer
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        self.csrf: str = ""

    def _headers(self, extra: dict[str, str] | None = None) -> dict[str, str]:
        h: dict[str, str] = {}
        if self.bearer:
            h["Authorization"] = f"Bearer {self.bearer}"
        elif self.csrf:
            h["X-CSRF-Token"] = self.csrf
        if extra:
            h.update(extra)
        return h

    def req(
        self,
        method: str,
        path: str,
        body: object = None,
        headers: dict[str, str] | None = None,
        raw: bytes | None = None,
        content_type: str | None = None,
    ) -> tuple[int, dict | list | bytes, dict[str, str]]:
        url = self.base + path
        data = None
        h = self._headers(headers)
        if raw is not None:
            data = raw
            if content_type:
                h["Content-Type"] = content_type
        elif body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            h["Content-Type"] = "application/json"
        r = urllib.request.Request(url, data=data, headers=h, method=method)
        try:
            with self.opener.open(r, timeout=60) as resp:
                payload = resp.read()
                rh = {k.lower(): v for k, v in resp.headers.items()}
                ct = rh.get("content-type", "")
                parsed = json.loads(payload.decode("utf-8")) if "json" in ct and payload else payload
                return resp.status, parsed, rh
        except urllib.error.HTTPError as e:
            payload = e.read()
            rh = {k.lower(): v for k, v in e.headers.items()}
            ct = rh.get("content-type", "")
            try:
                parsed = json.loads(payload.decode("utf-8")) if "json" in ct and payload else payload
            except Exception:
                parsed = payload
            return e.code, parsed, rh

    def upload_multipart(
        self,
        path: str,
        file_field: str,
        filename: str,
        content: bytes,
        fields: dict[str, str] | None = None,
        content_type: str = "application/octet-stream",
    ) -> tuple[int, dict | list | bytes, dict[str, str]]:
        boundary = "----hdg" + uuid.uuid4().hex
        parts = []
        for k, v in (fields or {}).items():
            parts.append(
                f"--{boundary}\r\nContent-Disposition: form-data; name=\"{k}\"\r\n\r\n{v}\r\n".encode("utf-8")
            )
        parts.append(
            f"--{boundary}\r\nContent-Disposition: form-data; name=\"{file_field}\"; filename=\"{filename}\"\r\n"
            f"Content-Type: {content_type}\r\n\r\n".encode("utf-8")
            + content
            + b"\r\n"
        )
        parts.append(f"--{boundary}--\r\n".encode("utf-8"))
        return self.req(
            "POST",
            path,
            raw=b"".join(parts),
            content_type=f"multipart/form-data; boundary={boundary}",
        )

    def login(self, username: str, password: str) -> dict:
        code, data, _ = self.req("POST", "/api/v2/auth/login", {"username": username, "password": password})
        assert code == 200, f"login failed for {username}: {code} {data}"
        assert isinstance(data, dict)
        self.csrf = data["csrf_token"]
        return data

    def json_ok(self, method: str, path: str, body: object = None, **kw) -> dict | list:
        code, data, _ = self.req(method, path, body, **kw)
        assert 200 <= code < 300, f"{method} {path} -> {code}: {data}"
        return data  # type: ignore[return-value]


def make_user(admin: Session, username: str, display: str, ws_id: int | None = None, roles: list[str] | None = None, is_admin: bool = False) -> tuple[int, str, Session]:
    payload: dict = {"username": username, "display_name": display, "is_platform_admin": is_admin}
    if ws_id is not None and roles is not None:
        payload["workspace_id"] = ws_id
        payload["roles"] = roles
    res = admin.json_ok("POST", "/api/v2/users", payload)
    assert isinstance(res, dict)
    uid = res["id"]
    token = res["invite_token"]
    pw = rand_pw()
    anon = Session()
    code, act, _ = anon.req("POST", "/api/v2/auth/activate", {"token": token, "password": pw})
    assert code == 200, f"activate failed: {code} {act}"
    # Verify replay fails
    code2, _, _ = anon.req("POST", "/api/v2/auth/activate", {"token": token, "password": rand_pw()})
    assert code2 in (400, 401, 404, 409, 410), f"invite replay should fail, got {code2}"
    sess = Session()
    sess.login(username, pw)
    return uid, pw, sess


def build_tar_bytes(entries: list[tuple[str, bytes, str | None]]) -> bytes:
    """Build tar bytes; entry is (name, data, linkname_if_symlink)."""
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w") as tf:
        for name, data, linkname in entries:
            ti = tarfile.TarInfo(name=name)
            if linkname is not None:
                ti.type = tarfile.SYMTYPE
                ti.linkname = linkname
                tf.addfile(ti)
            else:
                ti.size = len(data)
                tf.addfile(ti, io.BytesIO(data))
    return buf.getvalue()


def main() -> None:
    tmp = Path(tempfile.mkdtemp(prefix="hdg_v2_acc_"))
    try:
        anon = Session()

        # ---------- A01: Login, unified 401, legacy DG_KEYS disabled ----------
        c_old, d_old, _ = anon.req("GET", "/api/me", headers={"Authorization": "Bearer editor:fakekey"})
        assert c_old == 401, f"legacy /api/me should be 401, got {c_old}"
        assert isinstance(d_old, dict) and d_old.get("code") == "LEGACY_AUTH_DISABLED", f"unexpected {d_old}"
        c_old2, _, _ = anon.req("GET", "/api/v2/me", headers={"X-DG-Key": "fake-legacy-key"})
        assert c_old2 == 401
        c_u1, d_u1, _ = anon.req("POST", "/api/v2/auth/login", {"username": "no_such_user", "password": "wrong"})
        c_u2, d_u2, _ = anon.req("POST", "/api/v2/auth/login", {"username": ADMIN_USER, "password": "wrong_password"})
        assert c_u1 == 401 and c_u2 == 401
        assert d_u1.get("code") == d_u2.get("code") and d_u1.get("message") == d_u2.get("message"), (
            f"401 messages should match to avoid user enumeration: {d_u1} vs {d_u2}"
        )
        admin = Session()
        me_admin = admin.login(ADMIN_USER, ADMIN_PW)
        assert me_admin["user"]["is_platform_admin"] is True
        ok("A01", "Legacy DG_KEYS disabled (401 LEGACY_AUTH_DISABLED), unified invalid-creds 401, admin login ok")

        # ---------- Workspaces & Admin guards ----------
        ws_a = admin.json_ok("POST", "/api/v2/workspaces", {"code": "ws_alpha_" + secrets.token_hex(2), "name": "Alpha Workspace"})
        ws_b = admin.json_ok("POST", "/api/v2/workspaces", {"code": "ws_beta_" + secrets.token_hex(2), "name": "Beta Workspace"})
        wid_a, wid_b = ws_a["id"], ws_b["id"]

        # Admin cannot disable last active admin
        c_la, d_la, _ = admin.req("PATCH", f"/api/v2/users/{me_admin['user']['id']}", {"status": "DISABLED"})
        assert c_la == 409 and d_la.get("code") == "LAST_ADMIN", f"last admin: {c_la} {d_la}"

        # ---------- SUPER_ADMIN: Full platform authority without explicit workspace_member rows ----------
        caps_sa = admin.json_ok("GET", f"/api/v2/workspaces/{wid_a}/capabilities")
        assert set(caps_sa["roles"]) == {"dict_admin", "editor", "reviewer", "reader"}, f"super admin roles: {caps_sa}"
        assert {
            "admin:manage", "dict:manage", "dataset:write", "dataset:review",
            "dataset:archive", "transfer:upload", "dataset:read_published", "dataset:read_draft",
        }.issubset(set(caps_sa["actions"])), f"super admin actions: {caps_sa}"

        # Super admin can update own workspace membership freely (no SELF_GRANT_FORBIDDEN) and keeps full roles when empty
        admin.json_ok("PUT", f"/api/v2/workspaces/{wid_a}/members/{me_admin['user']['id']}", {"roles": ["editor"]})
        admin.json_ok("PUT", f"/api/v2/workspaces/{wid_a}/members/{me_admin['user']['id']}", {"roles": []})

        # Super admin can authorize OAuth PKCE S256 + refresh even without workspace_member row
        v_sa, ch_sa = make_pkce_pair()
        ar_sa = admin.json_ok("POST", "/api/v2/oauth/authorize", {
            "workspace_id": wid_a, "client_id": "hdg-cli", "redirect_uri": "http://127.0.0.1:49995/cb",
            "code_challenge": ch_sa, "code_challenge_method": "S256", "state": "sa1",
        })
        tk_sa1 = anon.json_ok("POST", "/api/v2/oauth/token", {
            "grant_type": "authorization_code", "code": ar_sa["code"],
            "code_verifier": v_sa, "redirect_uri": "http://127.0.0.1:49995/cb",
        })
        tk_sa2 = anon.json_ok("POST", "/api/v2/oauth/token", {
            "grant_type": "refresh_token", "refresh_token": tk_sa1["refresh_token"],
        })
        sdk_sa = Client(BASE, wid_a, access_token=tk_sa2["access_token"], refresh_token=tk_sa2["refresh_token"])

        # Super admin can manage dict/field/schema + dataset + direct upload + SDK async upload + self-publish + withdraw + archive/restore + reconcile
        sa_sfx = secrets.token_hex(2)
        sa_dict = admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/dictionaries", {
            "code": f"sa_dict_{sa_sfx}", "name": "超管测试字典", "category": "测试", "structure": "FLAT",
        })
        admin.json_ok("PUT", f"/api/v2/workspaces/{wid_a}/dictionaries/{sa_dict['id']}/versions/{sa_dict['draft_version_id']}/items", {
            "items": [{"code": "SA_OK", "label": "超管项", "sort_order": 10, "status": "ACTIVE"}],
        })
        admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/dictionaries/{sa_dict['id']}/versions/{sa_dict['draft_version_id']}/publish", {"note": "sa"})
        sa_ds = admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets", {
            "slug": f"sa/full-perm-{sa_sfx}", "title": "Super Admin DS", "modality": "表格",
            "task": "权限测试", "summary": "超管全权限校验", "source": "local", "license": "internal",
        })
        sa_did, sa_rid = sa_ds["id"], sa_ds["revision_id"]
        sa_dir = tmp / f"sa_upload_{sa_sfx}"
        sa_dir.mkdir()
        (sa_dir / "sa.csv").write_text("id,val\n1,ok\n2,ok\n", encoding="utf-8")
        sa_draft = sdk_sa.dataset(sa_did).fork()
        sa_plan = sa_draft.plan(sa_dir, mode="append", strategy="direct", subset="default", split="train", staging_dir=tmp / f"sa_stage_{sa_sfx}")
        sa_job = sa_draft.upload(sa_plan, note="super admin sdk upload")
        sa_job.wait_for_ingest(timeout_sec=60)
        admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{sa_did}/revisions/{sa_rid}/submit")
        admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{sa_did}/revisions/{sa_rid}/publish")
        admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{sa_did}/revisions/{sa_rid}/withdraw", {"note": "sa withdraw"})
        admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{sa_did}/archive")
        admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{sa_did}/restore")
        admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/reconcile")
        sa_events = admin.json_ok("GET", f"/api/v2/workspaces/{wid_a}/events?limit=100")
        ev_actions = {e["action"] for e in sa_events}
        assert {"workspace_create", "dict_publish", "publish", "withdraw"}.issubset(ev_actions), f"super admin audit missing actions: {ev_actions}"
        anon.json_ok("POST", "/api/v2/oauth/revoke", {"token": tk_sa2["refresh_token"]})
        ok("SUPER_ADMIN", "Full platform permissions verified (all roles/actions, OAuth PKCE+SDK ingest, dict, self-publish, withdraw, archive/restore, full audit)")

        # ---------- A02: Invite single-use + Reset link revokes session & SDK token ----------
        sfx = secrets.token_hex(3)
        dict_admin_id, _, dict_admin = make_user(admin, f"dictadmin_{sfx}", "Dict Admin", wid_a, ["dict_admin"])
        ed_rev_id, ed_rev_pw, ed_rev = make_user(admin, f"edrev_{sfx}", "Editor+Reviewer", wid_a, ["editor", "reviewer"])
        rev_id, _, reviewer = make_user(admin, f"rev_{sfx}", "Independent Reviewer", wid_a, ["reviewer"])
        ed_b_id, _, ed_wsb_reader = make_user(admin, f"cross_{sfx}", "Cross User", wid_a, ["editor"])
        admin.json_ok("PUT", f"/api/v2/workspaces/{wid_b}/members/{ed_b_id}", {"roles": ["reader"]})
        reader_id, _, reader = make_user(admin, f"reader_{sfx}", "Reader", wid_a, ["reader"])

        # Issue OAuth token for ed_rev in ws_a, then reset password and verify BOTH session & OAuth token revoked
        verifier, challenge = make_pkce_pair()
        auth_res = ed_rev.json_ok("POST", "/api/v2/oauth/authorize", {
            "workspace_id": wid_a,
            "client_id": "hdg-cli",
            "redirect_uri": "http://127.0.0.1:49999/cb",
            "code_challenge": challenge,
            "code_challenge_method": "S256",
            "state": "st1",
        })
        tok_res = anon.json_ok("POST", "/api/v2/oauth/token", {
            "grant_type": "authorization_code",
            "code": auth_res["code"],
            "code_verifier": verifier,
            "redirect_uri": "http://127.0.0.1:49999/cb",
        })
        sdk_sess_old = Session(bearer=tok_res["access_token"])
        assert sdk_sess_old.req("GET", "/api/v2/me")[0] == 200
        reset = admin.json_ok("POST", f"/api/v2/users/{ed_rev_id}/reset-link")
        assert ed_rev.req("GET", "/api/v2/me")[0] == 401, "old web session must be revoked on reset"
        assert sdk_sess_old.req("GET", "/api/v2/me")[0] == 401, "old oauth token must be revoked on reset"
        new_pw = rand_pw()
        assert anon.req("POST", "/api/v2/auth/reset-password", {"token": reset["reset_token"], "password": new_pw})[0] == 200
        assert anon.req("POST", "/api/v2/auth/reset-password", {"token": reset["reset_token"], "password": rand_pw()})[0] != 200
        ed_rev.login(f"edrev_{sfx}", new_pw)
        ok("A02", "Single-use invite, replay rejected, reset-link revoked web session + OAuth token")

        # ---------- A03: Multi-workspace isolation & OAuth workspace scope ----------
        v_x, ch_x = make_pkce_pair()
        ar_x = ed_wsb_reader.json_ok("POST", "/api/v2/oauth/authorize", {
            "workspace_id": wid_a,
            "client_id": "hdg-cli",
            "redirect_uri": "http://127.0.0.1:49998/cb",
            "code_challenge": ch_x,
            "code_challenge_method": "S256",
            "state": "s2",
        })
        tk_x = anon.json_ok("POST", "/api/v2/oauth/token", {
            "grant_type": "authorization_code",
            "code": ar_x["code"],
            "code_verifier": v_x,
            "redirect_uri": "http://127.0.0.1:49998/cb",
        })
        scoped_ws_a = Session(bearer=tk_x["access_token"])
        assert scoped_ws_a.req("GET", f"/api/v2/workspaces/{wid_a}/datasets")[0] == 200
        assert scoped_ws_a.req("GET", f"/api/v2/workspaces/{wid_b}/datasets")[0] == 403, "cross-ws oauth token must be 403"
        c_wb, _, _ = ed_wsb_reader.req("POST", f"/api/v2/workspaces/{wid_b}/datasets", {
            "slug": "illegal/ds", "title": "Illegal", "modality": "表格",
            "task": "t", "summary": "s", "source": "src", "license": "lic",
        })
        assert c_wb == 403, f"reader in ws_b cannot create dataset: {c_wb}"
        ok("A03", "Multi-workspace RBAC & workspace-scoped OAuth token isolation enforced")

        # ---------- D01: Dictionary CSV atomic import with dup/cycle/missing parent ----------
        dct = dict_admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/dictionaries", {
            "code": "land_class", "name": "地物分类", "category": "遥感", "structure": "TREE",
        })
        dct_id = dct["id"]
        dv1_id = dct["draft_version_id"]
        bad_csv = (
            "code,label,aliases,parent_code,sort_order,status,description\n"
            "A,甲,,MISSING_PARENT,10,ACTIVE,missing parent\n"
            "B,乙,,C,20,ACTIVE,cycle 1\n"
            "C,丙,,B,30,ACTIVE,cycle 2\n"
            "D,丁,,,40,ACTIVE,ok\n"
            "D,重复,,,50,ACTIVE,duplicate\n"
        ).encode("utf-8")
        c_bad, d_bad, _ = dict_admin.upload_multipart(
            f"/api/v2/workspaces/{wid_a}/dictionaries/{dct_id}/versions/{dv1_id}/import",
            "file", "bad.csv", bad_csv, content_type="text/csv",
        )
        assert c_bad == 422, f"bad csv should 422, got {c_bad} {d_bad}"
        errs = json.dumps(d_bad, ensure_ascii=False)
        assert "MISSING_PARENT" in errs or "父节点" in errs or "missing" in errs.lower()
        items_after = dict_admin.json_ok("GET", f"/api/v2/workspaces/{wid_a}/dictionaries/{dct_id}/versions/{dv1_id}/items")
        assert len(items_after) == 0, "atomic import must not commit partial rows"

        good_csv = (
            "code,label,aliases,parent_code,sort_order,status,description\n"
            "NAT,自然地物,,,10,ACTIVE,root\n"
            "WATER,水体,湖泊|河流,NAT,20,ACTIVE,water\n"
            "FOREST,林地,树林,NAT,30,ACTIVE,forest\n"
            "ROAD,道路,公路,,40,ACTIVE,road\n"
        ).encode("utf-8")
        dict_admin.upload_multipart(
            f"/api/v2/workspaces/{wid_a}/dictionaries/{dct_id}/versions/{dv1_id}/import",
            "file", "good.csv", good_csv, content_type="text/csv",
        )
        dict_admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/dictionaries/{dct_id}/versions/{dv1_id}/publish", {"note": "v1"})
        ok("D01", "Dictionary CSV invalid batch rolled back atomically with line errors; valid tree published")

        # ---------- D02: Field defs + Schema v1 + consistent validation across direct & SDK ----------
        f_cls = dict_admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/fields", {
            "code": "class_code", "name": "分类编码", "data_type": "string",
            "required": True, "dictionary_id": dct_id,
        })
        f_score = dict_admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/fields", {
            "code": "score", "name": "置信度", "data_type": "decimal",
            "required": True, "min_value": "0", "max_value": "1",
        })
        sch = dict_admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/schemas", {
            "code": "rs_cls_v1", "name": "遥感分类模板",
            "fields": [
                {"field_id": f_cls["id"], "dict_version_id": dv1_id, "required": True},
                {"field_id": f_score["id"], "required": True},
            ],
        })
        sv1_id = sch["version_id"]
        dict_admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/schemas/{sch['id']}/versions/{sv1_id}/publish")

        ds_d = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets", {
            "slug": "rs/dict-check", "title": "Dict Check DS", "modality": "表格",
            "task": "分类", "summary": "校验测试", "source": "local", "license": "internal",
            "schema_version_id": sv1_id,
        })
        did_d, rid_d1 = ds_d["id"], ds_d["revision_id"]

        bad_data = "sample_id,class_code,score\ns1,INVALID_CODE,1.5\ns2,WATER,0.9\n".encode("utf-8")
        c_dir, d_dir, _ = ed_rev.upload_multipart(
            f"/api/v2/workspaces/{wid_a}/datasets/{did_d}/revisions/{rid_d1}/files",
            "file", "bad.csv", bad_data, {"subset": "default", "split": "train", "path": "train/bad.csv"}, "text/csv",
        )
        assert c_dir == 422, f"direct upload should reject dict/range error: {c_dir} {d_dir}"
        bad_txt = json.dumps(d_dir, ensure_ascii=False)
        assert "class_code" in bad_txt or "INVALID_CODE" in bad_txt

        # Valid upload using FOREST & WATER
        good_data = "sample_id,class_code,score\ns1,WATER,0.85\ns2,FOREST,0.95\n".encode("utf-8")
        c_ok, _, _ = ed_rev.upload_multipart(
            f"/api/v2/workspaces/{wid_a}/datasets/{did_d}/revisions/{rid_d1}/files",
            "file", "train.csv", good_data, {"subset": "default", "split": "train", "path": "train/train.csv"}, "text/csv",
        )
        assert c_ok == 200
        ok("D02", "Field dict & decimal range rules reject invalid rows with locatable errors; valid CSV accepted")

        # ---------- A04: Duty separation (creator/submitter with reviewer role CANNOT self-approve) ----------
        ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_d}/revisions/{rid_d1}/submit")
        c_self, d_self, _ = ed_rev.req("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_d}/revisions/{rid_d1}/publish")
        assert c_self == 403 and d_self.get("code") == "SELF_REVIEW_FORBIDDEN", f"self review: {c_self} {d_self}"
        reviewer.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_d}/revisions/{rid_d1}/publish")
        ok("A04", "Duty separation blocked self-approval (403 SELF_REVIEW_FORBIDDEN); independent reviewer published v1")

        # ---------- D03: Dict v2 disables FOREST -> impact exact -> upgrade blocked -> v1 keeps snapshot ----------
        dv2 = dict_admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/dictionaries/{dct_id}/versions", {"from_version": 1})
        dv2_id = dv2["id"]
        v2_csv = (
            "code,label,aliases,parent_code,sort_order,status,description\n"
            "NAT,自然地物,,,10,ACTIVE,root\n"
            "WATER,水体,湖泊|河流,NAT,20,ACTIVE,water\n"
            "FOREST,林地,树林,NAT,30,DISABLED,disabled\n"
            "ROAD,道路,公路,,40,ACTIVE,road\n"
        ).encode("utf-8")
        dict_admin.upload_multipart(
            f"/api/v2/workspaces/{wid_a}/dictionaries/{dct_id}/versions/{dv2_id}/import",
            "file", "v2.csv", v2_csv, content_type="text/csv",
        )
        imp = dict_admin.json_ok("GET", f"/api/v2/workspaces/{wid_a}/dictionaries/{dct_id}/versions/{dv2_id}/impact")
        assert "FOREST" in json.dumps(imp) or imp.get("affected_records", 0) >= 1 or imp.get("affected_rows", 0) >= 1 or imp.get("referencing_fields", 0) >= 1, (
            f"impact should report FOREST / refs: {imp}"
        )
        dict_admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/dictionaries/{dct_id}/versions/{dv2_id}/publish", {"note": "disable FOREST"})

        # Fork v2 draft from v1; create schema v2 binding dv2
        fork_d = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_d}/revisions/{rid_d1}/fork")
        rid_d2 = fork_d["id"]
        sch2 = dict_admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/schemas", {
            "code": "rs_cls_v2", "name": "遥感分类模板 v2",
            "fields": [
                {"field_id": f_cls["id"], "dict_version_id": dv2_id, "required": True},
                {"field_id": f_score["id"], "required": True},
            ],
        })
        sv2_id = sch2["version_id"]
        dict_admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/schemas/{sch2['id']}/versions/{sv2_id}/publish")
        c_upg, d_upg, _ = ed_rev.req("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_d}/revisions/{rid_d2}/changes", {
            "upgrade_schema_version_id": sv2_id,
        })
        assert c_upg in (409, 422), f"upgrading draft with disabled FOREST should be blocked: {c_upg} {d_upg}"
        # Published v1 still references old snapshot (dv1)
        spec_v1 = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_d}/revisions/{rid_d1}/spec")
        assert str(dv1_id) in json.dumps(spec_v1) or "\"version\": 1" in json.dumps(spec_v1)
        ok("D03", f"Dict v2 impact reported ({imp}); draft upgrade blocked ({c_upg}); v1 kept immutable snapshot")

        # ---------- C01–C03: OAuth PKCE S256 + SDK push/pull/receipt lock + offline tamper ----------
        v_s, ch_s = make_pkce_pair()
        ar_s = ed_rev.json_ok("POST", "/api/v2/oauth/authorize", {
            "workspace_id": wid_a, "client_id": "hdg-cli", "redirect_uri": "http://127.0.0.1:49997/cb",
            "code_challenge": ch_s, "code_challenge_method": "S256", "state": "sdk",
        })
        # Bad verifier rejected
        c_bv, _, _ = anon.req("POST", "/api/v2/oauth/token", {
            "grant_type": "authorization_code", "code": ar_s["code"],
            "code_verifier": "wrong_verifier_00000000000000000000000000000000000", "redirect_uri": "http://127.0.0.1:49997/cb",
        })
        assert c_bv in (400, 401)
        # Re-issue & exchange properly + test refresh rotation
        ar_s2 = ed_rev.json_ok("POST", "/api/v2/oauth/authorize", {
            "workspace_id": wid_a, "client_id": "hdg-cli", "redirect_uri": "http://127.0.0.1:49997/cb",
            "code_challenge": ch_s, "code_challenge_method": "S256", "state": "sdk2",
        })
        tk1 = anon.json_ok("POST", "/api/v2/oauth/token", {
            "grant_type": "authorization_code", "code": ar_s2["code"],
            "code_verifier": v_s, "redirect_uri": "http://127.0.0.1:49997/cb",
        })
        tk2 = anon.json_ok("POST", "/api/v2/oauth/token", {
            "grant_type": "refresh_token", "refresh_token": tk1["refresh_token"],
        })
        assert tk2["access_token"] != tk1["access_token"]
        # Old refresh token cannot be reused
        assert anon.req("POST", "/api/v2/oauth/token", {"grant_type": "refresh_token", "refresh_token": tk1["refresh_token"]})[0] in (400, 401)
        sdk_ed = Client(BASE, wid_a, access_token=tk2["access_token"], refresh_token=tk2["refresh_token"])

        # Reader SDK client for pull/verify
        v_r, ch_r = make_pkce_pair()
        ar_r = reader.json_ok("POST", "/api/v2/oauth/authorize", {
            "workspace_id": wid_a, "client_id": "hdg-cli", "redirect_uri": "http://127.0.0.1:49996/cb",
            "code_challenge": ch_r, "code_challenge_method": "S256", "state": "r1",
        })
        tk_r = anon.json_ok("POST", "/api/v2/oauth/token", {
            "grant_type": "authorization_code", "code": ar_r["code"],
            "code_verifier": v_r, "redirect_uri": "http://127.0.0.1:49996/cb",
        })
        sdk_rd = Client(BASE, wid_a, access_token=tk_r["access_token"], refresh_token=tk_r["refresh_token"])

        pull_dir = tmp / "pull_v1"
        sdk_rd.dataset(did_d).snapshot(1).download(pull_dir)
        ver_ok = verify_receipt_dir(pull_dir)
        assert ver_ok["ok"] is True, f"local verify failed: {ver_ok}"
        # Tamper a downloaded file and verify offline detection
        pulled_csv = pull_dir / "train" / "train.csv"
        assert pulled_csv.exists(), f"missing pulled file: {list(pull_dir.rglob('*'))}"
        pulled_csv.write_text("tampered\n", encoding="utf-8")
        ver_bad = verify_receipt_dir(pull_dir)
        assert ver_bad["ok"] is False, "tampered file must fail offline verify"
        # Revoke OAuth token
        anon.json_ok("POST", "/api/v2/oauth/revoke", {"token": tk_r["refresh_token"]})
        ok("C01-C03", "OAuth PKCE S256, refresh rotation, SDK pull/verify receipt, offline tamper detection, revoke")

        # ---------- T01–T06: Small-file TAR pack (505 files), bad pack, chunked out-of-order + resume + idempotency ----------
        ds_t = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets", {
            "slug": "mm/transfer-suite", "title": "Transfer Suite", "modality": "多模态",
            "task": "传输测试", "summary": "TAR与分片", "source": "local", "license": "internal",
        })
        did_t, rid_t1 = ds_t["id"], ds_t["revision_id"]

        small_dir = tmp / "small505"
        small_dir.mkdir()
        for i in range(505):
            (small_dir / f"item_{i:04d}.txt").write_text(f"payload-{i}\n", encoding="utf-8")
        draft_t = sdk_ed.dataset(did_t).fork()
        plan_t = draft_t.plan(small_dir, mode="append", strategy="auto", subset="default", split="train", staging_dir=tmp / "pack_stage")
        assert len(plan_t.objects) == 1 and plan_t.objects[0].kind == "PACK", f"expected 1 TAR pack, got {plan_t.objects}"
        job_t = draft_t.upload(plan_t, note="505 small files")
        receipt_t = job_t.wait_for_ingest(timeout_sec=60)
        assert receipt_t is not None
        tid = job_t.id
        mf = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}/manifest")
        assert len(mf["files"]) == 505, f"expected 505 individual manifest entries, got {len(mf['files'])}"
        # Duplicate complete is idempotent
        c_dup, d_dup, _ = ed_rev.req("POST", f"/api/v2/workspaces/{wid_a}/transfers/{tid}/complete")
        assert c_dup in (200, 202), f"duplicate complete failed: {c_dup} {d_dup}"
        ok("T01-T02", "505 small files auto-packed via SDK TAR, unpacked into 505 logical manifest entries, idempotent complete")

        # Malformed TAR pack (symlink + traversal) must be rejected
        bad_tar = build_tar_bytes([("../evil.txt", b"x", None), ("sym.txt", b"", "/etc/passwd")])
        bad_sha = sha256_bytes(bad_tar)
        rev_t_info = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}")
        t_bad = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}/transfers", {
            "expected_generation": rev_t_info["card"]["generation"],
            "mode": "append", "strategy": "pack", "manifest_digest": bad_sha, "note": "bad tar test",
        })
        btid = t_bad["task"]["id"]
        ed_rev.json_ok("PUT", f"/api/v2/workspaces/{wid_a}/transfers/{btid}/manifest/1", {
            "objects": [{
                "object_index": 1, "kind": "PACK", "display_name": "bad.tar",
                "total_bytes": len(bad_tar), "sha256": bad_sha, "part_size": 8 * 1024 * 1024,
            }],
            "entries": [{
                "path": "evil/a.txt", "subset": "default", "split": "other",
                "bytes": 1, "sha256": sha256_bytes(b"x"), "modality": "text",
                "operation": "add", "object_index": 1, "member_index": 0,
            }],
        })
        pf = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/transfers/{btid}/preflight")
        oid_bad = pf["objects"][0]["id"]
        ed_rev.req("PUT", f"/api/v2/workspaces/{wid_a}/transfers/{btid}/objects/{oid_bad}/parts/1",
                   raw=bad_tar, content_type="application/octet-stream",
                   headers={"X-Part-Offset": "0", "X-Part-Length": str(len(bad_tar)), "X-Part-Sha256": bad_sha})
        c_bc, d_bc, _ = ed_rev.req("POST", f"/api/v2/workspaces/{wid_a}/transfers/{btid}/objects/{oid_bad}/complete")
        if c_bc == 200:
            ed_rev.req("POST", f"/api/v2/workspaces/{wid_a}/transfers/{btid}/complete")
            for _ in range(30):
                btd = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/transfers/{btid}")
                if btd["task"]["state"] in ("FAILED", "INGESTED"):
                    break
                time.sleep(0.3)
            assert btd["task"]["state"] == "FAILED", f"malformed tar pack must fail, got {btd}"
        ed_rev.req("POST", f"/api/v2/workspaces/{wid_a}/transfers/{btid}/cancel")
        ok("T03", "Malformed TAR pack with traversal/symlink rejected cleanly")

        # Chunked out-of-order upload + resume skipping confirmed parts + conflict on altered part + missing part blocks complete
        big_len = 16 * 1024 * 1024 + 12345  # 3 parts of 8 MiB
        part_sz = 8 * 1024 * 1024
        blob = os.urandom(big_len)
        blob_sha = sha256_bytes(blob)
        rev_t_info = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}")
        t_ch = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}/transfers", {
            "expected_generation": rev_t_info["card"]["generation"],
            "mode": "append", "strategy": "direct", "manifest_digest": blob_sha, "note": "chunk test",
        }, headers={"Idempotency-Key": "idem-" + uuid.uuid4().hex})
        ctid = t_ch["task"]["id"]
        ed_rev.json_ok("PUT", f"/api/v2/workspaces/{wid_a}/transfers/{ctid}/manifest/1", {
            "objects": [{
                "object_index": 1, "kind": "FILE", "display_name": "bin/large.bin",
                "total_bytes": big_len, "sha256": blob_sha, "part_size": part_sz,
            }],
            "entries": [{
                "path": "bin/large.bin", "subset": "default", "split": "train",
                "bytes": big_len, "sha256": blob_sha, "modality": "binary",
                "operation": "add", "object_index": 1, "member_index": 0,
            }],
        })
        pf_ch = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/transfers/{ctid}/preflight")
        oid_ch = pf_ch["objects"][0]["id"]
        p1, p2, p3 = blob[:part_sz], blob[part_sz:2*part_sz], blob[2*part_sz:]
        # Upload part 3 BEFORE part 1 (out of order)
        ed_rev.json_ok("PUT", f"/api/v2/workspaces/{wid_a}/transfers/{ctid}/objects/{oid_ch}/parts/3",
                       raw=p3, content_type="application/octet-stream",
                       headers={"X-Part-Offset": str(2*part_sz), "X-Part-Length": str(len(p3)), "X-Part-Sha256": sha256_bytes(p3)})
        ed_rev.json_ok("PUT", f"/api/v2/workspaces/{wid_a}/transfers/{ctid}/objects/{oid_ch}/parts/1",
                       raw=p1, content_type="application/octet-stream",
                       headers={"X-Part-Offset": "0", "X-Part-Length": str(len(p1)), "X-Part-Sha256": sha256_bytes(p1)})
        # Conflict on altered part 1 (small body avoids HTTP/1.1 early-409 BrokenPipe race on 8 MiB write)
        bad_p1 = b"X" * 1024
        c_conf, _, _ = ed_rev.req("PUT", f"/api/v2/workspaces/{wid_a}/transfers/{ctid}/objects/{oid_ch}/parts/1",
                                  raw=bad_p1, content_type="application/octet-stream",
                                  headers={"X-Part-Offset": "0", "X-Part-Length": str(len(p1)), "X-Part-Sha256": sha256_bytes(bad_p1)})
        assert c_conf == 409, f"altered part retry should be 409, got {c_conf}"
        # Missing part 2 blocks object complete
        c_miss, _, _ = ed_rev.req("POST", f"/api/v2/workspaces/{wid_a}/transfers/{ctid}/objects/{oid_ch}/complete")
        assert c_miss in (400, 409, 422), f"missing part should block complete: {c_miss}"
        # Check resume list shows parts 1 and 3 only
        plist = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/transfers/{ctid}/objects/{oid_ch}/parts")
        nums = sorted(p["part_number"] for p in plist["confirmed_parts"])
        assert nums == [1, 3], f"expected [1, 3], got {nums}"
        # Upload missing part 2 and complete
        ed_rev.json_ok("PUT", f"/api/v2/workspaces/{wid_a}/transfers/{ctid}/objects/{oid_ch}/parts/2",
                       raw=p2, content_type="application/octet-stream",
                       headers={"X-Part-Offset": str(part_sz), "X-Part-Length": str(len(p2)), "X-Part-Sha256": sha256_bytes(p2)})
        ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/transfers/{ctid}/objects/{oid_ch}/complete")
        ed_rev.req("POST", f"/api/v2/workspaces/{wid_a}/transfers/{ctid}/complete")
        for _ in range(60):
            ctd = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/transfers/{ctid}")
            if ctd["task"]["state"] in ("INGESTED", "FAILED"):
                break
            time.sleep(0.3)
        assert ctd["task"]["state"] == "INGESTED", f"chunked transfer failed: {ctd}"
        ok("T04-T06", "Chunked out-of-order upload, conflict 409 on altered part, missing-part block, resume & assemble")

        # ---------- A05: Disable user pauses active transfer; super admin can pause/resume/cancel others' task ----------
        u_tmp_id, _, u_tmp = make_user(admin, f"tmped_{sfx}", "Temp Editor", wid_a, ["editor"])
        rev_t_info = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}")
        t_p = u_tmp.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}/transfers", {
            "expected_generation": rev_t_info["card"]["generation"],
            "mode": "append", "strategy": "direct", "manifest_digest": "0" * 64, "note": "pause test",
        })
        ptid = t_p["task"]["id"]
        # Super admin can pause & resume another user's transfer task
        admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/transfers/{ptid}/pause")
        admin.json_ok("POST", f"/api/v2/workspaces/{wid_a}/transfers/{ptid}/resume")
        admin.json_ok("PUT", f"/api/v2/workspaces/{wid_a}/members/{u_tmp_id}", {"roles": ["reader"]})
        ptd = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/transfers/{ptid}")
        assert ptd["task"]["state"] == "PAUSED", f"revoking editor must pause active transfer, got {ptd['task']['state']}"
        admin.json_ok("PATCH", f"/api/v2/users/{u_tmp_id}", {"status": "DISABLED"})
        assert u_tmp.req("GET", "/api/v2/me")[0] == 401
        ok("A05", "Super admin paused/resumed other's task; revoking editor paused active transfer; disabling user invalidated session")

        # ---------- L01–L04: Generation conflict, publish, withdraw repoint, rollback fork, archive/restore, concurrency, reconcile ----------
        # Cancel paused transfer (as reviewer, unblocking draft after creator lost editor role)
        c_cp, d_cp, _ = ed_rev.req("POST", f"/api/v2/workspaces/{wid_a}/transfers/{ptid}/cancel")
        assert c_cp == 200, f"reviewer cancel paused task failed: {c_cp} {d_cp}"
        # Generation conflict
        rev_det = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}")
        cur_gen = rev_det["card"]["generation"]
        c_gc, _, _ = ed_rev.req("PATCH", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}", {
            "title": "Stale Update", "modality": "多模态", "task": "传输测试",
            "summary": "s", "source": "local", "license": "internal",
            "expected_generation": max(0, cur_gen - 1),
        })
        assert c_gc == 409, f"stale generation should be 409, got {c_gc}"

        # Concurrent submit test -> [200, 409]
        def do_submit(_):
            c, d, _ = ed_rev.req("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}/submit")
            return c, d
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as ex:
            results = list(ex.map(do_submit, range(2)))
        codes = sorted(r[0] for r in results)
        assert codes == [200, 409], f"concurrent submit expected [200, 409], got {results}"
        reviewer.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}/publish")

        # Fork v2 -> publish v2 -> withdraw v2 -> default_revision_id repoints to v1!
        f2 = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}/fork")
        rid_t2 = f2["id"]
        ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t2}/submit")
        reviewer.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t2}/publish")
        ds_after_v2 = reviewer.json_ok("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}")
        assert ds_after_v2["dataset"]["default_revision_id"] == rid_t2
        reviewer.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t2}/withdraw", {"note": "QA issue"})
        ds_after_wd = reviewer.json_ok("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}")
        assert ds_after_wd["dataset"]["default_revision_id"] == rid_t1, (
            f"default pointer should repoint to v1 ({rid_t1}), got {ds_after_wd['dataset']['default_revision_id']}"
        )
        # Archive & restore must NOT reopen withdrawn v2
        reviewer.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/archive")
        assert reader.req("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}")[0] in (403, 404)
        reviewer.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/restore")
        r_v2 = reviewer.json_ok("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t2}")
        assert r_v2["card"]["state"] == "WITHDRAWN", "restore must NOT reopen withdrawn revision"
        # Rollback fork from historical published v1
        f3 = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}/fork")
        assert f3["id"] not in (rid_t1, rid_t2)
        # Reconcile DB vs disk
        rec = reviewer.json_ok("POST", f"/api/v2/workspaces/{wid_a}/reconcile")
        assert rec.get("missing_count", 0) == 0, f"reconcile found missing objects: {rec}"
        ok("L01-L04", f"Gen conflict 409, concurrent submit [200,409], withdraw repointed default->v1, restore kept withdrawn, reconcile clean")

        # ---------- §23 Performance checks ----------
        # 1) Range download 206 + 416 on 16 MiB file
        mf_ch = [f for f in ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}/manifest")["files"] if f["path"] == "bin/large.bin"]
        assert mf_ch
        aid_ch = mf_ch[0]["id"]
        c_rg, d_rg, h_rg = reader.req("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}/files/{aid_ch}/content",
                                      headers={"Range": "bytes=0-1048575"})
        assert c_rg == 206 and len(d_rg) == 1048576 and d_rg == blob[:1048576]
        c_416, _, _ = reader.req("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_t}/revisions/{rid_t1}/files/{aid_ch}/content",
                                 headers={"Range": f"bytes={big_len + 10}-{big_len + 20}"})
        assert c_416 == 416

        # 2) 50k-row CSV import + preview P95 <= 500ms
        ds_p = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets", {
            "slug": "perf/rows50k", "title": "Perf 50k", "modality": "表格",
            "task": "压测", "summary": "50k行", "source": "synth", "license": "internal",
        })
        did_p, rid_p = ds_p["id"], ds_p["revision_id"]
        buf = io.StringIO()
        buf.write("id,label,val\n")
        for i in range(50000):
            buf.write(f"{i},WATER,{(i % 100) / 100:.2f}\n")
        csv50 = buf.getvalue().encode("utf-8")
        t0 = time.perf_counter()
        c_50, d_50, _ = ed_rev.upload_multipart(
            f"/api/v2/workspaces/{wid_a}/datasets/{did_p}/revisions/{rid_p}/files",
            "file", "rows50k.csv", csv50, {"subset": "default", "split": "train", "path": "train/rows50k.csv"}, "text/csv",
        )
        imp_s = time.perf_counter() - t0
        assert c_50 == 200 and imp_s <= 20.0, f"50k import: {c_50} in {imp_s:.2f}s"
        aid_50 = d_50["asset_id"]
        latencies = []
        for pg in [1, 100, 500, 1200, 2400]:
            tp = time.perf_counter()
            cr, dr, _ = ed_rev.req("GET", f"/api/v2/workspaces/{wid_a}/datasets/{did_p}/revisions/{rid_p}/files/{aid_50}/rows?page={pg}")
            latencies.append((time.perf_counter() - tp) * 1000)
            assert cr == 200 and len(dr["rows"]) == 20
        p95_prev = sorted(latencies)[int(0.95 * (len(latencies) - 1))]
        assert p95_prev <= 500, f"50k preview P95 too slow: {p95_prev:.1f}ms"

        # 3) Bulk seed 1,000 datasets x 3 revisions into isolated test PG -> catalog P95 <= 1s
        sql_seed = f"""
        INSERT INTO dataset(workspace_id, owner_id, owner_name, slug, archived)
        SELECT {wid_a}, {ed_rev_id}, 'Editor+Reviewer', 'bulk/ds-' || g, false
        FROM generate_series(1, 1000) g
        ON CONFLICT DO NOTHING;
        INSERT INTO revision(dataset_id, number, state, title, modality, task, summary, source, license, tags, created_by)
        SELECT d.id, v, CASE v WHEN 1 THEN 'PUBLISHED' WHEN 2 THEN 'PUBLISHED' ELSE 'DRAFT' END,
               'Bulk Dataset ' || d.slug,
               CASE (d.id % 3) WHEN 0 THEN '表格' WHEN 1 THEN '图像' ELSE '多模态' END,
               'bulk', 'perf', 'synth', 'internal', '', {ed_rev_id}
        FROM dataset d CROSS JOIN generate_series(1, 3) v
        WHERE d.workspace_id = {wid_a} AND d.slug LIKE 'bulk/ds-%'
        ON CONFLICT DO NOTHING;
        """
        subprocess.run(
            ["docker", "exec", "-i", PG_CONTAINER, "psql", "-v", "ON_ERROR_STOP=1", "-U", "harnessdg", "-d", "harnessdg"],
            input=sql_seed.encode("utf-8"), check=True, stdout=subprocess.DEVNULL,
        )
        cat_ms = []
        for _ in range(10):
            tc = time.perf_counter()
            cc, dc, _ = ed_rev.req("GET", f"/api/v2/workspaces/{wid_a}/datasets?q=bulk")
            cat_ms.append((time.perf_counter() - tc) * 1000)
            assert cc == 200
        p95_cat = sorted(cat_ms)[int(0.95 * (len(cat_ms) - 1))]
        assert p95_cat <= 1000, f"1k catalog P95 too slow: {p95_cat:.1f}ms"
        ok("§23 PERF", f"Range 206/416 ok, 50k CSV import {imp_s:.2f}s, 50k preview P95 {p95_prev:.1f}ms, 1k×3 catalog P95 {p95_cat:.1f}ms")

        # ---------- S01–S04: V2.1 AI for Science (auto-slug, dict options, README, AI query, dual-mode governance + lineage) ----------
        opts = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/dictionaries/options")
        for code in ["ds_modality", "ds_category", "ds_task", "ds_source", "ds_license", "ds_tag", "ds_kind", "master_domain"]:
            assert code in opts and len(opts[code]) >= 3, f"missing seeded dict options for {code}: {opts.get(code)}"
        sug = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/datasets/suggest-slug")
        assert "/" in sug["slug"]
        # Create two source datasets with AUTO-GENERATED slugs (slug omitted!) + category + tags + README
        s_a = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets", {
            "title": "临床受试者基线表", "modality": "表格", "category": "临床受试者",
            "task": "实体主数据融合", "summary": "队列A基线", "source": "实验室仪器采集",
            "license": "仅限内部科研", "tags": "含时空坐标,需脱敏",
            "readme_md": "# 队列A\n- 包含 subject_id 与年龄",
        })
        assert "/" in s_a["slug"] and s_a["slug"].startswith("ws_alpha")
        ed_rev.upload_multipart(
            f"/api/v2/workspaces/{wid_a}/datasets/{s_a['id']}/revisions/{s_a['revision_id']}/files",
            "file", "cohort_a.csv",
            "subject_id,age,city,score\nSUBJ-01,34,Beijing,0.8\nSUBJ-02,42,Shanghai,0.9\n".encode("utf-8"),
            {"subset": "default", "split": "train", "path": "train/cohort_a.csv"}, "text/csv",
        )
        # Update README on draft
        ed_rev.json_ok("PUT", f"/api/v2/workspaces/{wid_a}/datasets/{s_a['id']}/revisions/{s_a['revision_id']}/readme", {
            "readme_md": "# 队列A（已修订）\n| 字段 | 含义 |\n|---|---|\n| subject_id | 受试者唯一编号 |",
        })
        s_b = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/datasets", {
            "title": "临床受试者随访表", "modality": "表格", "category": "临床受试者",
            "task": "实体主数据融合", "summary": "队列B随访", "source": "合作科研机构共享",
            "license": "仅限内部科研", "tags": "持续更新",
        })
        ed_rev.upload_multipart(
            f"/api/v2/workspaces/{wid_a}/datasets/{s_b['id']}/revisions/{s_b['revision_id']}/files",
            "file", "cohort_b.csv",
            "subject_id,city,followup_status\nSUBJ-01,Hangzhou,ACTIVE\nSUBJ-03,Shenzhen,DONE\n".encode("utf-8"),
            {"subset": "default", "split": "train", "path": "train/cohort_b.csv"}, "text/csv",
        )
        # S03: AI exploration context, catalog, profile, query + group_by + SQL injection guard
        ai_ctx = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/ai/context")
        assert ai_ctx["version"] == "2.1.0" and "master_domains" in ai_ctx
        ai_cat = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/ai/catalog?category={urllib.parse.quote('临床受试者')}")
        assert ai_cat["total"] >= 2
        ai_prof = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/ai/datasets/{s_a['id']}/profile")
        assert ai_prof["manifest_summary"]["rows"] == 2 and "队列A" in ai_prof["readme_md"]
        assert len(ai_prof["data_profile"]) >= 3
        ai_q = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/ai/datasets/{s_a['id']}/query", {
            "filters": [{"field": "score", "op": "gte", "value": 0.85}],
            "select": ["subject_id", "city"],
            "group_by": "city",
            "limit": 10,
        })
        assert ai_q["total_matched"] == 1 and ai_q["rows"][0]["subject_id"] == "SUBJ-02"
        # SQL injection / bad field name rejected with 422
        c_inj, _, _ = ed_rev.req("POST", f"/api/v2/workspaces/{wid_a}/ai/datasets/{s_a['id']}/query", {
            "filters": [{"field": "city; DROP TABLE dataset;--", "op": "eq", "value": "x"}],
        })
        assert c_inj == 422, f"invalid field name should return 422, got {c_inj}"

        # S04: Mode 1 (DERIVED_DATASET) + Mode 2 (MASTER_DATA subject) + external_ai_agent callback + lineage
        provs = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/ai/governance/providers")
        assert {"builtin_merge_clean", "builtin_master_entity", "external_ai_agent"}.issubset({p["key"] for p in provs})
        job_m1 = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/ai/governance/jobs", {
            "job_type": "DERIVED_DATASET", "name": "临床多源清洗汇总",
            "provider_key": "builtin_merge_clean",
            "source_inputs": [{"dataset_id": s_a["id"]}, {"dataset_id": s_b["id"]}],
            "pipeline_spec": {"dedup_by": "subject_id", "drop_empty_rows": True},
            "auto_run": True,
        })
        assert job_m1["state"] == "SUCCEEDED" and job_m1["result_summary"]["output_rows"] == 3, job_m1
        job_m2 = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/ai/governance/jobs", {
            "job_type": "MASTER_DATA", "name": "受试者主数据集",
            "provider_key": "builtin_master_entity",
            "master_domain": "subject", "entity_key_field": "subject_id",
            "source_inputs": [{"dataset_id": s_a["id"]}, {"dataset_id": s_b["id"]}],
            "pipeline_spec": {"conflict_strategy": "latest_non_null"},
            "auto_run": True,
        })
        assert job_m2["state"] == "SUCCEEDED" and job_m2["result_summary"]["entity_count"] == 3, job_m2
        lin_up = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/ai/datasets/{job_m2['target_dataset_id']}/lineage")
        assert len(lin_up["upstream"]) == 2
        lin_dn = ed_rev.json_ok("GET", f"/api/v2/workspaces/{wid_a}/ai/datasets/{s_a['id']}/lineage")
        assert len(lin_dn["downstream"]) >= 2
        # External AI Agent SPI hook -> QUEUED -> callback SUCCEEDED
        job_ext = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/ai/governance/jobs", {
            "job_type": "MASTER_DATA", "name": "设备主数据外部Agent",
            "provider_key": "external_ai_agent",
            "master_domain": "device", "entity_key_field": "device_id",
            "source_inputs": [{"dataset_id": s_a["id"]}],
            "auto_run": True,
        })
        assert job_ext["state"] == "QUEUED"
        job_ext_done = ed_rev.json_ok("POST", f"/api/v2/workspaces/{wid_a}/ai/governance/jobs/{job_ext['id']}/callback", {
            "state": "SUCCEEDED", "result_summary": {"entity_count": 5}, "readme_md": "# 外部Agent回写说明",
        })
        assert job_ext_done["state"] == "SUCCEEDED"
        ok("S01-S04", "Auto-slug, 8 dict option sets, README MD, AI context/catalog/profile/query+422 guard, Mode1 derived + Mode2 master data + external callback + lineage")

        print(f"\nALL {len(PASS_LOG)} ACCEPTANCE & PERF CHECKS PASSED.", flush=True)
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    main()
