"""hdg CLI for HarnessDG V2.0."""
from __future__ import annotations

import argparse
import json
import sys
import tempfile
import webbrowser
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib import parse

from . import __version__
from .client import (
    ApiException, Client, EXIT_AUTH, EXIT_CONFLICT, EXIT_INGEST,
    EXIT_INTERRUPTED, EXIT_OK, EXIT_PREFLIGHT, make_pkce_pair,
)
from .transfer import build_plan, verify_receipt_dir


def _emit(data, as_json: bool, text: str = ""):
    if as_json:
        print(json.dumps(data, ensure_ascii=False, indent=2))
    else:
        print(text or json.dumps(data, ensure_ascii=False, indent=2))


def cmd_doctor(args):
    info = {
        "sdk_version": __version__,
        "python": sys.version.split()[0],
        "profile_exists": (Path.home() / ".config" / "harnessdg" / "profile.json").is_file(),
    }
    _emit(info, args.json, f"HarnessDG SDK {__version__} · Python {info['python']} · 登录配置={'已存在' if info['profile_exists'] else '未登录'}")
    return EXIT_OK


def cmd_whoami(args):
    c = Client.from_profile(args.workspace)
    me = c.me()
    caps = c.capabilities()
    out = {"user": me["user"], "workspace_id": c.workspace_id, "roles": caps["roles"], "actions": caps["actions"]}
    _emit(out, args.json, f"{me['user']['display_name']} ({me['user']['username']}) · 工作区 {c.workspace_id} · 角色={','.join(caps['roles'])}")
    return EXIT_OK


def cmd_logout(args):
    c = Client.from_profile()
    c.logout()
    _emit({"ok": True}, args.json, "已注销本机授权并清除本地凭据")
    return EXIT_OK


def cmd_login(args):
    verifier, challenge = make_pkce_pair()
    captured = {}

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            q = parse.parse_qs(parse.urlparse(self.path).query)
            captured["code"] = (q.get("code") or [""])[0]
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.end_headers()
            self.wfile.write("<h3>HarnessDG 授权完成，可以关闭此标签页。</h3>".encode("utf-8"))
        def log_message(self, format, *a):
            pass

    srv = HTTPServer(("127.0.0.1", 0), Handler)
    port = srv.server_address[1]
    redirect_uri = f"http://127.0.0.1:{port}/callback"
    auth_url = f"{args.server.rstrip('/')}/?oauth_cli=1&workspace={parse.quote(str(args.workspace))}&redirect_uri={parse.quote(redirect_uri)}&code_challenge={challenge}&code_challenge_method=S256"
    print(f"请在浏览器打开以下地址完成授权:\n{auth_url}", flush=True)
    try:
        webbrowser.open(auth_url)
    except Exception:
        pass
    srv.handle_request()
    srv.server_close()
    code = captured.get("code", "")
    if not code:
        print("未收到授权码", file=sys.stderr)
        return EXIT_AUTH
    c = Client(args.server, 0)
    tok = c.json("POST", "/api/v2/oauth/token", {
        "grant_type": "authorization_code",
        "code": code,
        "code_verifier": verifier,
        "redirect_uri": redirect_uri,
    })
    c.workspace_id = int(tok["workspace_id"])
    c.access_token = tok["access_token"]
    c.refresh_token = tok["refresh_token"]
    me = c.me()
    c.save_profile(me["user"]["username"], tok.get("workspace_code", ""))
    _emit({"ok": True, "username": me["user"]["username"], "workspace_id": c.workspace_id}, args.json,
          f"登录成功: {me['user']['username']} (工作区 {tok.get('workspace_code', c.workspace_id)})")
    return EXIT_OK


def cmd_datasets_list(args):
    c = Client.from_profile(args.workspace)
    items = c.list_datasets(q=args.task or "")
    text = "\n".join(f"{d['slug']}\t{d['modality']}\t{d['state']}\tv{d['number']}\t{d['rows']} 行" for d in items) or "(无数据)"
    _emit(items, args.json, text)
    return EXIT_OK


def cmd_versions_list(args):
    c = Client.from_profile(args.workspace)
    vers = c.dataset(args.slug).versions()
    text = "\n".join(f"v{v['number']}\t{v['state']}\tgen={v['generation']}" for v in vers) or "(无版本)"
    _emit(vers, args.json, text)
    return EXIT_OK


def cmd_check(args):
    plan = build_plan(args.dir, mode=args.mode, strategy=args.strategy, subset=args.subset, split=args.split)
    data = {
        "ok": not plan.errors,
        "files": len(plan.entries),
        "objects": len(plan.objects),
        "packs": sum(1 for o in plan.objects if o.kind == "PACK"),
        "manifest_digest": plan.manifest_digest,
        "excluded": plan.excluded,
        "errors": plan.errors,
    }
    _emit(data, args.json, f"预检{'通过' if data['ok'] else '失败'}: {data['files']} 文件, {data['objects']} 传输对象 ({data['packs']} 包), {len(plan.errors)} 错误")
    return EXIT_OK if data["ok"] else EXIT_PREFLIGHT


def cmd_push(args):
    c = Client.from_profile(args.workspace)
    ds = c.dataset(args.dataset)
    draft = ds.fork()
    with tempfile.TemporaryDirectory() as tmp:
        plan = draft.plan(args.dir, mode=args.mode, strategy=args.strategy, subset=args.subset, split=args.split, staging_dir=Path(tmp))
        if plan.errors:
            _emit({"errors": plan.errors}, args.json, f"预检失败：{len(plan.errors)} 处阻断项")
            return EXIT_PREFLIGHT
        job = draft.upload(plan, note=args.note or "")
        receipt = job.wait_for_ingest()
        if args.submit:
            draft.submit(expected_generation=receipt["new_generation"], note=args.note or "")
        _emit(receipt, args.json, f"已入湖: 批次 {receipt['code']} · 文件 {receipt['file_count']} · 行 {receipt['row_count']} · 代次 {receipt['new_generation']}")
    return EXIT_OK


def cmd_pull(args):
    c = Client.from_profile(args.workspace)
    snap = c.dataset(args.slug).snapshot(version=args.version)
    res = snap.download(args.out, subset=args.subset, split=args.split, include_related=args.include_related, resume=args.resume)
    _emit(res, args.json, f"下载完成 ({snap.version}): 总计 {res['total']} 文件 (新下载 {res['downloaded']}, 跳过 {res['skipped']})")
    return EXIT_OK


def cmd_verify(args):
    res = verify_receipt_dir(args.dir)
    _emit(res, args.json, f"校验{'通过' if res['ok'] else '失败'}: 通过 {res.get('verified',0)}, 缺失 {len(res['missing'])}, 摘要不符 {len(res['mismatched'])}")
    return EXIT_OK if res["ok"] else EXIT_PREFLIGHT


def main(argv=None):
    parser = argparse.ArgumentParser(prog="hdg", description="HarnessDG V2.0 CLI")
    parser.add_argument("--json", action="store_true")
    sub = parser.add_subparsers(dest="cmd", required=True)

    sub.add_parser("doctor")

    p_login = sub.add_parser("login")
    p_login.add_argument("--server", required=True)
    p_login.add_argument("--workspace", default="default")

    p_who = sub.add_parser("whoami")
    p_who.add_argument("--workspace")
    sub.add_parser("logout")

    p_ds = sub.add_parser("datasets")
    ds_sub = p_ds.add_subparsers(dest="ds_cmd", required=True)
    p_dsl = ds_sub.add_parser("list")
    p_dsl.add_argument("--task")
    p_dsl.add_argument("--workspace")

    p_ver = sub.add_parser("versions")
    ver_sub = p_ver.add_subparsers(dest="ver_cmd", required=True)
    p_verl = ver_sub.add_parser("list")
    p_verl.add_argument("slug")
    p_verl.add_argument("--workspace")

    p_chk = sub.add_parser("check")
    p_chk.add_argument("dir")
    p_chk.add_argument("--mode", default="append")
    p_chk.add_argument("--strategy", default="auto")
    p_chk.add_argument("--subset", default="default")
    p_chk.add_argument("--split", default="other")

    p_push = sub.add_parser("push")
    p_push.add_argument("dir")
    p_push.add_argument("--dataset", required=True)
    p_push.add_argument("--workspace")
    p_push.add_argument("--mode", default="append")
    p_push.add_argument("--strategy", default="auto")
    p_push.add_argument("--subset", default="default")
    p_push.add_argument("--split", default="other")
    p_push.add_argument("--note")
    p_push.add_argument("--submit", action="store_true")

    p_pull = sub.add_parser("pull")
    p_pull.add_argument("slug")
    p_pull.add_argument("--version")
    p_pull.add_argument("--workspace")
    p_pull.add_argument("--subset", default="")
    p_pull.add_argument("--split", default="")
    p_pull.add_argument("--out", required=True)
    p_pull.add_argument("--include-related", action="store_true")
    p_pull.add_argument("--resume", action="store_true", default=True)

    p_verf = sub.add_parser("verify")
    p_verf.add_argument("dir")

    args = parser.parse_args(argv)
    try:
        if args.cmd == "doctor":
            return sys.exit(cmd_doctor(args))
        if args.cmd == "login":
            return sys.exit(cmd_login(args))
        if args.cmd == "whoami":
            return sys.exit(cmd_whoami(args))
        if args.cmd == "logout":
            return sys.exit(cmd_logout(args))
        if args.cmd == "datasets":
            return sys.exit(cmd_datasets_list(args))
        if args.cmd == "versions":
            return sys.exit(cmd_versions_list(args))
        if args.cmd == "check":
            return sys.exit(cmd_check(args))
        if args.cmd == "push":
            return sys.exit(cmd_push(args))
        if args.cmd == "pull":
            return sys.exit(cmd_pull(args))
        if args.cmd == "verify":
            return sys.exit(cmd_verify(args))
    except ApiException as ex:
        _emit({"code": ex.code, "message": str(ex), "request_id": ex.request_id}, args.json, f"错误 ({ex.code}): {ex}")
        return sys.exit(ex.exit_code())
    except ValueError as ex:
        _emit({"code": "PREFLIGHT_FAILED", "message": str(ex)}, args.json, f"预检失败: {ex}")
        return sys.exit(EXIT_PREFLIGHT)


if __name__ == "__main__":
    main()
