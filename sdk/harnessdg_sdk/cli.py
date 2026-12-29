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


def cmd_ai(args):
    c = Client.from_profile(getattr(args, "workspace", None))
    as_json = bool(getattr(args, "json", False))
    if args.ai_cmd == "context":
        data = c.ai_context()
        _emit(data, as_json, f"{data['platform']} v{data['version']} · 数据集 {data['datasets_summary']['total_datasets']} · 字典 {len(data['dictionaries'])}")
    elif args.ai_cmd == "search":
        data = c.ai_catalog(
            q=args.q or "", category=args.category or "", tag=args.tag or "",
            modality=args.modality or "", task=args.task or "",
            dataset_kind=args.kind or "", master_domain=args.domain or "",
            limit=args.limit,
        )
        lines = [f"{i['slug']}\t{i['dataset_kind']}\t{i['category'] or '-'}\t{i['rows']}行\t{i['title']}" for i in data["items"]]
        _emit(data, as_json, "\n".join(lines) or "(无匹配数据集)")
    elif args.ai_cmd == "profile":
        data = c.ai_profile(args.slug)
        _emit(data, as_json)
    elif args.ai_cmd == "query":
        filters = json.loads(args.filters) if args.filters else []
        select = [s.strip() for s in args.select.split(",") if s.strip()] if args.select else []
        agg = json.loads(args.agg) if args.agg else None
        data = c.ai_query(
            args.slug, filters=filters, select=select, search=args.search or "",
            group_by=args.group_by or "", agg=agg, limit=args.limit, offset=args.offset,
        )
        _emit(data, as_json)
    elif args.ai_cmd == "lineage":
        data = c.lineage(args.slug)
        _emit(data, as_json)
    elif args.ai_cmd == "governance":
        if args.gov_cmd == "providers":
            data = c.governance_providers()
            _emit(data, as_json, "\n".join(f"{p['key']}\t{p['display_name']}\t{','.join(p['supported_job_types'])}" for p in data))
        else:
            data = c.list_governance_jobs()
            _emit(data, as_json, "\n".join(f"{j['code']}\t{j['job_type']}\t{j['state']}\t{j.get('target_slug','')}" for j in data) or "(无任务)")
    return EXIT_OK


def cmd_v3(args):
    c = Client.from_profile(getattr(args, "workspace", None))
    as_json = bool(getattr(args, "json", False))
    if args.cmd == "branch":
        if args.b_cmd == "list":
            _emit(c.list_branches(args.slug), as_json)
        elif args.b_cmd == "create":
            _emit(c.create_branch(args.slug, args.name, from_revision_id=args.from_rev, create_draft=not args.no_draft), as_json)
    elif args.cmd == "tag":
        if args.t_cmd == "list":
            _emit(c.list_tags(args.slug), as_json)
        elif args.t_cmd == "create":
            _emit(c.create_tag(args.slug, args.name, args.revision_id, note=args.note or ""), as_json)
    elif args.cmd == "mr":
        if args.m_cmd == "list":
            _emit(c.list_merge_requests(args.slug, state=args.state or ""), as_json)
        elif args.m_cmd == "create":
            _emit(c.create_merge_request(args.slug, args.source_branch_id, args.target_branch_id, title=args.title or ""), as_json)
        elif args.m_cmd == "approve":
            _emit(c.approve_merge_request(args.slug, args.mr_id), as_json)
        elif args.m_cmd == "merge":
            _emit(c.merge_merge_request(args.slug, args.mr_id), as_json)
    elif args.cmd == "quality":
        if args.q_cmd == "report":
            _emit(c.quality_report(args.slug, args.revision_id), as_json)
        elif args.q_cmd == "eval":
            _emit(c.evaluate_quality(args.slug, args.revision_id), as_json)
        elif args.q_cmd == "waive":
            _emit(c.waive_quality_warning(args.slug, args.revision_id, args.rule_code, args.reason), as_json)
    elif args.cmd == "token":
        if args.tok_cmd == "list":
            _emit(c.list_tokens(token_type=args.type or ""), as_json)
        elif args.tok_cmd == "revoke":
            _emit(c.revoke_token(args.token_id), as_json)
    elif args.cmd == "share":
        if args.sh_cmd == "list":
            _emit(c.list_share_views(args.slug), as_json)
        elif args.sh_cmd == "revoke":
            _emit(c.revoke_share_view(args.slug, args.share_view_id), as_json)
    elif args.cmd == "transfer":
        _emit(c.json("GET", c._ws("/transfers")), as_json)
    elif args.cmd == "contrib":
        _emit(c.contrib_create_session(args.token, title=args.title or ""), as_json)
    elif args.cmd == "search":
        _emit(c.search_v3(q=args.q, modality=args.modality or "", category=args.category or "", limit=args.limit), as_json)
    return EXIT_OK


def cmd_mcp_bridge(args):
    """Stdio-to-HTTP bridge for MCP 2025-11-25 (/api/v3/mcp)."""
    c = Client(args.server, 0, access_token=args.token or "")
    for line in sys.stdin:
        raw = line.strip()
        if not raw:
            continue
        try:
            payload = json.loads(raw)
        except Exception as exc:
            sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": str(exc)}}) + "\n")
            sys.stdout.flush()
            continue
        status, resp = c.mcp_call(payload)
        if status == 202 or not resp:
            continue
        sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
        sys.stdout.flush()
    return EXIT_OK


def main(argv=None):
    parser = argparse.ArgumentParser(prog="hdg", description="HarnessDG V2.1 CLI (AI for Science)")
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

    ai_common = argparse.ArgumentParser(add_help=False)
    ai_common.add_argument("--workspace", default=argparse.SUPPRESS)
    ai_common.add_argument("--json", action="store_true", default=argparse.SUPPRESS)

    p_ai = sub.add_parser("ai", parents=[ai_common], help="AI-friendly exploration, query & governance")
    ai_sub = p_ai.add_subparsers(dest="ai_cmd", required=True)
    ai_sub.add_parser("context", parents=[ai_common])
    p_ais = ai_sub.add_parser("search", parents=[ai_common])
    p_ais.add_argument("--q")
    p_ais.add_argument("--category")
    p_ais.add_argument("--tag")
    p_ais.add_argument("--modality")
    p_ais.add_argument("--task")
    p_ais.add_argument("--kind")
    p_ais.add_argument("--domain")
    p_ais.add_argument("--limit", type=int, default=20)
    p_aip = ai_sub.add_parser("profile", parents=[ai_common])
    p_aip.add_argument("slug")
    p_aiq = ai_sub.add_parser("query", parents=[ai_common])
    p_aiq.add_argument("slug")
    p_aiq.add_argument("--filters", help='JSON array, e.g. [{"field":"class_code","op":"eq","value":"WATER"}]')
    p_aiq.add_argument("--select", help="Comma-separated fields")
    p_aiq.add_argument("--search")
    p_aiq.add_argument("--group-by")
    p_aiq.add_argument("--agg", help='JSON object, e.g. {"op":"avg","field":"score"}')
    p_aiq.add_argument("--limit", type=int, default=20)
    p_aiq.add_argument("--offset", type=int, default=0)
    p_ail = ai_sub.add_parser("lineage", parents=[ai_common])
    p_ail.add_argument("slug")
    p_aig = ai_sub.add_parser("governance", parents=[ai_common])
    aig_sub = p_aig.add_subparsers(dest="gov_cmd", required=True)
    aig_sub.add_parser("providers", parents=[ai_common])
    aig_sub.add_parser("list", parents=[ai_common])

    # V3 commands (branch, tag, mr, quality, token, share, transfer, contrib)
    p_br = sub.add_parser("branch", parents=[ai_common], help="Manage dataset branches")
    br_sub = p_br.add_subparsers(dest="b_cmd", required=True)
    p_brl = br_sub.add_parser("list", parents=[ai_common])
    p_brl.add_argument("slug")
    p_brc = br_sub.add_parser("create", parents=[ai_common])
    p_brc.add_argument("slug")
    p_brc.add_argument("name")
    p_brc.add_argument("--from-rev", type=int)
    p_brc.add_argument("--no-draft", action="store_true")

    p_tag = sub.add_parser("tag", parents=[ai_common], help="Manage immutable dataset tags")
    tg_sub = p_tag.add_subparsers(dest="t_cmd", required=True)
    p_tgl = tg_sub.add_parser("list", parents=[ai_common])
    p_tgl.add_argument("slug")
    p_tgc = tg_sub.add_parser("create", parents=[ai_common])
    p_tgc.add_argument("slug")
    p_tgc.add_argument("name")
    p_tgc.add_argument("--revision-id", type=int, required=True)
    p_tgc.add_argument("--note", default="")

    p_mr = sub.add_parser("mr", parents=[ai_common], help="Manage merge requests")
    mr_sub = p_mr.add_subparsers(dest="m_cmd", required=True)
    p_mrl = mr_sub.add_parser("list", parents=[ai_common])
    p_mrl.add_argument("slug")
    p_mrl.add_argument("--state", default="")
    p_mrc = mr_sub.add_parser("create", parents=[ai_common])
    p_mrc.add_argument("slug")
    p_mrc.add_argument("--source-branch-id", type=int, required=True)
    p_mrc.add_argument("--target-branch-id", type=int)
    p_mrc.add_argument("--title", default="")
    p_mra = mr_sub.add_parser("approve", parents=[ai_common])
    p_mra.add_argument("slug")
    p_mra.add_argument("mr_id", type=int)
    p_mrm = mr_sub.add_parser("merge", parents=[ai_common])
    p_mrm.add_argument("slug")
    p_mrm.add_argument("mr_id", type=int)

    p_q = sub.add_parser("quality", parents=[ai_common], help="Tiered quality gate & WARNING waivers")
    q_sub = p_q.add_subparsers(dest="q_cmd", required=True)
    p_qr = q_sub.add_parser("report", parents=[ai_common])
    p_qr.add_argument("slug")
    p_qr.add_argument("--revision-id", type=int, required=True)
    p_qe = q_sub.add_parser("eval", parents=[ai_common])
    p_qe.add_argument("slug")
    p_qe.add_argument("--revision-id", type=int, required=True)
    p_qw = q_sub.add_parser("waive", parents=[ai_common])
    p_qw.add_argument("slug")
    p_qw.add_argument("--revision-id", type=int, required=True)
    p_qw.add_argument("--rule-code", required=True)
    p_qw.add_argument("--reason", required=True)

    p_tok = sub.add_parser("token", parents=[ai_common], help="Manage scoped access tokens")
    tok_sub = p_tok.add_subparsers(dest="tok_cmd", required=True)
    p_tokl = tok_sub.add_parser("list", parents=[ai_common])
    p_tokl.add_argument("--type", default="")
    p_tokr = tok_sub.add_parser("revoke", parents=[ai_common])
    p_tokr.add_argument("token_id", type=int)

    p_sh = sub.add_parser("share", parents=[ai_common], help="Manage masked share views")
    sh_sub = p_sh.add_subparsers(dest="sh_cmd", required=True)
    p_shl = sh_sub.add_parser("list", parents=[ai_common])
    p_shl.add_argument("slug")
    p_shr = sh_sub.add_parser("revoke", parents=[ai_common])
    p_shr.add_argument("slug")
    p_shr.add_argument("share_view_id", type=int)

    sub.add_parser("transfer", parents=[ai_common], help="List upload/transfer tasks")

    p_ctb = sub.add_parser("contrib", parents=[ai_common], help="Open isolated external contribution session")
    p_ctb.add_argument("--token", required=True)
    p_ctb.add_argument("--title", default="")

    p_srch = sub.add_parser("search", parents=[ai_common], help="V3 ACL-filtered hybrid search")
    p_srch.add_argument("q")
    p_srch.add_argument("--modality", default="")
    p_srch.add_argument("--category", default="")
    p_srch.add_argument("--limit", type=int, default=20)

    p_mcp = sub.add_parser("mcp", help="Stdio-to-HTTP bridge for MCP 2025-11-25")
    p_mcp.add_argument("--server", required=True)
    p_mcp.add_argument("--token", required=True)

    args = parser.parse_args(argv)
    try:
        if args.cmd == "mcp":
            return sys.exit(cmd_mcp_bridge(args))
        if args.cmd in ("branch", "tag", "mr", "quality", "token", "share", "transfer", "contrib", "search"):
            return sys.exit(cmd_v3(args))
        if args.cmd == "ai":
            return sys.exit(cmd_ai(args))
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
