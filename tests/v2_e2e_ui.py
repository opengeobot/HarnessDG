#!/usr/bin/env python3
"""HarnessDG V2.0 live headed Playwright E2E test suite.

Targets http://127.0.0.1:52023 (or DG_E2E_URL).
Reads DG_BOOTSTRAP_ADMIN_USER / DG_BOOTSTRAP_ADMIN_PASSWORD from env.
NEVER prints passwords, session cookies, CSRF tokens, or invite/reset tokens.
NEVER captures screenshots while a one-time invite/reset link modal is open.
"""
from __future__ import annotations

import os
import secrets
import shutil
import tempfile
import urllib.error
import urllib.request
from pathlib import Path
from playwright.sync_api import sync_playwright, Page, BrowserContext

BASE = os.environ.get("DG_E2E_URL", "http://127.0.0.1:52023").rstrip("/")
ADMIN_USER = os.environ["DG_BOOTSTRAP_ADMIN_USER"]
ADMIN_PW = os.environ["DG_BOOTSTRAP_ADMIN_PASSWORD"]
SHOT_DIR = Path(
    os.environ.get(
        "DG_SCREENSHOTS",
        "/root/.gemini/antigravity/brain/66658a20-4ccd-418c-8b0d-dfb336232175/scratch/v2_e2e_shots",
    )
)
SHOT_DIR.mkdir(parents=True, exist_ok=True)


def rand_pw() -> str:
    return "E2e@" + secrets.token_hex(6) + "7z"


def assert_no_overflow(page: Page, label: str) -> None:
    metrics = page.evaluate(
        "() => ({sw: document.documentElement.scrollWidth, iw: window.innerWidth})"
    )
    assert metrics["sw"] <= metrics["iw"] + 1, (
        f"Horizontal overflow at {label}: scrollWidth={metrics['sw']} > innerWidth={metrics['iw']}"
    )


def watch_errors(page: Page, bucket: list[str]) -> None:
    page.on("pageerror", lambda err: bucket.append(f"PAGEERROR: {err}"))
    page.on(
        "console",
        lambda msg: bucket.append(f"CONSOLE_ERROR: {msg.text}")
        if msg.type == "error"
        and "Failed to load resource: the server responded with a status of 401" not in msg.text
        and "status of 422" not in msg.text
        and "status of 409" not in msg.text
        and "status of 403" not in msg.text
        else None,
    )
    page.on(
        "response",
        lambda res: bucket.append(f"HTTP_{res.status}: {res.url}")
        if res.status >= 500
        else None,
    )


def login_ui(page: Page, username: str, password: str) -> None:
    page.goto(BASE, wait_until="networkidle")
    page.get_by_placeholder("请输入用户名").fill(username)
    page.get_by_placeholder("请输入密码").fill(password)
    page.get_by_role("button", name="登录").click()
    page.wait_for_selector("header.topBar", timeout=15000)


def logout_ui(page: Page) -> None:
    page.get_by_role("button", name="退出登录").click()
    page.wait_for_selector('input[placeholder="请输入用户名"]', timeout=10000)


def switch_workspace(page: Page, ws_name: str) -> None:
    sel = page.get_by_label("切换工作区")
    if sel.count() > 0:
        sel.select_option(label=ws_name)
        page.wait_for_timeout(400)


def shot(page: Page, name: str) -> None:
    page.wait_for_timeout(300)
    page.screenshot(path=str(SHOT_DIR / name), full_page=True)


def main() -> None:
    sfx = secrets.token_hex(3)
    ws_code = f"e2e_{sfx}"
    ws_name = f"E2E验收组_{sfx}"
    dict_user = f"e2eda_{sfx}"
    ed_user = f"e2eed_{sfx}"
    rev_user = f"e2erev_{sfx}"
    dict_pw = rand_pw()
    ed_pw = rand_pw()
    rev_pw = rand_pw()

    tmp = Path(tempfile.mkdtemp(prefix="hdg_e2e_"))
    errors: list[str] = []

    try:
        # Clean old shots
        for f in SHOT_DIR.glob("*.png"):
            f.unlink()

        with sync_playwright() as p:
            headless = os.environ.get("DG_HEADLESS", "0") == "1"
            browser = p.chromium.launch(headless=headless)

            # ==================== 1. Login page & Mobile login ====================
            ctx: BrowserContext = browser.new_context(viewport={"width": 1440, "height": 900})
            page = ctx.new_page()
            page.set_default_timeout(12000)
            watch_errors(page, errors)
            page.goto(BASE, wait_until="networkidle")
            assert_no_overflow(page, "login-1440")
            # Wrong creds unified error
            page.get_by_placeholder("请输入用户名").fill("nonexistent_user")
            page.get_by_placeholder("请输入密码").fill("wrong_pass_123")
            page.get_by_role("button", name="登录").click()
            page.wait_for_selector("text=账号或密码不正确", timeout=10000)
            shot(page, "01_login.png")

            # Forgot password dialog
            page.locator("button.textLink", has_text="忘记密码").click()
            page.wait_for_selector("dialog[open]", timeout=5000)
            page.locator("dialog[open]").get_by_role("button").last.click()

            # Admin login — verify ALL 9 tabs are visible for Platform Super Admin
            page.get_by_placeholder("请输入用户名").fill(ADMIN_USER)
            page.get_by_placeholder("请输入密码").fill(ADMIN_PW)
            page.get_by_role("button", name="登录").click()
            page.wait_for_selector("header.topBar", timeout=15000)
            for tab_name in ["数据集目录", "AI 治理", "我的传输", "待审核", "数据字典", "归档库", "审计日志", "系统管理", "客户端与帮助"]:
                assert page.locator("nav.subNav").get_by_role("button", name=tab_name).count() >= 1, f"Super admin missing tab: {tab_name}"

            # ==================== 2. Admin tab: create workspace + 3 users ====================
            page.locator("nav.subNav").get_by_role("button", name="系统管理").click()
            page.wait_for_selector("h1:has-text('系统管理')", timeout=10000)
            assert_no_overflow(page, "admin-1440")

            # Create workspace
            page.get_by_role("button", name="新建工作区").click()
            dlg = page.locator("dialog[open]")
            dlg.get_by_placeholder("城市调查组").fill(ws_name)
            dlg.get_by_placeholder("city").fill(ws_code)
            dlg.get_by_role("button", name="创建工作区").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)
            switch_workspace(page, ws_name)

            # Verify super admin can create dataset (with auto-slug + dict dropdowns!), upload CSV, submit AND self-publish right in the UI!
            page.locator("nav.subNav").get_by_role("button", name="数据集目录").click()
            page.wait_for_selector("h1:has-text('数据集目录')", timeout=10000)
            page.get_by_role("button", name="新建数据集").click()
            d_sa = page.locator("dialog[open]")
            d_sa.get_by_placeholder("例如 城市地表调查").fill("超管全权限验证")
            # Wait for auto-generated slug
            page.wait_for_timeout(400)
            slug_inp = d_sa.locator(".slugRow input").first
            slug_v1 = slug_inp.input_value()
            assert "/" in slug_v1, f"Expected auto-generated slug, got: {slug_v1!r}"
            d_sa.get_by_role("button", name="重新生成").click()
            page.wait_for_timeout(400)
            slug_v2 = slug_inp.input_value()
            assert "/" in slug_v2 and slug_v2 != slug_v1, f"Expected regenerated unique slug, got: {slug_v2!r}"
            tas_sa = d_sa.locator("textarea")
            if tas_sa.count() > 0:
                tas_sa.nth(0).fill("验证平台超级管理员拥有全量业务操作权限")
            if tas_sa.count() > 1:
                tas_sa.nth(1).fill("# 超管验证数据集\n- 自动生成标识\n- 字典下拉选项")
            d_sa.get_by_role("button", name="创建草稿").click()
            page.wait_for_selector("h1:has-text('超管全权限验证')", timeout=10000)
            sa_csv = tmp / "sa_check.csv"
            sa_csv.write_text("id,label\n1,WATER\n2,ROAD\n", encoding="utf-8")
            page.get_by_role("button", name="上传文件").click()
            d_up = page.locator("dialog[open]")
            d_up.locator('input[type="file"]').set_input_files(str(sa_csv))
            d_up.get_by_role("button", name="上传并检查").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=15000)
            page.wait_for_selector("text=sa_check.csv", timeout=10000)
            page.get_by_role("button", name="提交审核").click()
            page.wait_for_selector("button:has-text('审核发布')", timeout=10000)
            page.once("dialog", lambda dlg: dlg.accept())
            page.get_by_role("button", name="审核发布").click()
            page.wait_for_selector("text=已发布", timeout=10000)
            page.locator("nav.subNav").get_by_role("button", name="审计日志").click()
            page.wait_for_selector("h1:has-text('审计日志')", timeout=10000)
            page.locator("nav.subNav").get_by_role("button", name="系统管理").click()
            page.wait_for_selector("h1:has-text('系统管理')", timeout=10000)

            def create_and_capture_invite(uname: str, dname: str, role_label: str) -> str:
                page.get_by_role("button", name="开通账号").click()
                d = page.locator("dialog[open]")
                d.get_by_placeholder("linchen").fill(uname)
                d.get_by_placeholder("林辰").fill(dname)
                # Pick workspace if select exists
                ws_sel = d.locator("select")
                if ws_sel.count() > 0:
                    ws_sel.first.select_option(label=f"{ws_name} ({ws_code})")
                # Uncheck any defaults, then check target role
                for i in range(d.locator('input[type="checkbox"]').count()):
                    cb = d.locator('input[type="checkbox"]').nth(i)
                    if cb.is_checked():
                        cb.uncheck()
                d.get_by_label(role_label).check()
                d.get_by_role("button", name="创建并生成邀请链接").click()
                # Wait for one-time link modal — extract link silently, do NOT print or screenshot!
                page.wait_for_selector("dialog[open] code, dialog[open] input[readonly], dialog[open] pre", timeout=10000)
                link_text = page.locator("dialog[open]").inner_text()
                import re
                m = re.search(r"/\?activate=([A-Za-z0-9_-]+)", link_text)
                assert m, "Could not find one-time activation link in dialog"
                tok = m.group(1)
                page.locator("dialog[open] button.primary").click()
                page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)
                return tok

            tok_dict = create_and_capture_invite(dict_user, f"字典管理员_{sfx}", "字典管理员")
            tok_ed = create_and_capture_invite(ed_user, f"数据编辑_{sfx}", "数据编辑")
            tok_rev = create_and_capture_invite(rev_user, f"独立审核员_{sfx}", "审核员")
            shot(page, "02_admin.png")

            # Activate dict_admin via UI in a separate context (screenshot BEFORE typing password)
            act_ctx = browser.new_context(viewport={"width": 1440, "height": 900})
            act_page = act_ctx.new_page()
            watch_errors(act_page, errors)
            act_page.goto(f"{BASE}/?activate={tok_dict}", wait_until="networkidle")
            act_page.wait_for_selector("h1:has-text('激活个人账号')", timeout=10000)
            shot(act_page, "03_activate.png")
            pw_inputs = act_page.locator('input[type="password"]')
            pw_inputs.nth(0).fill(dict_pw)
            if pw_inputs.count() > 1:
                pw_inputs.nth(1).fill(dict_pw)
            act_page.locator('button.primary').click()
            act_page.wait_for_selector("text=密码已设置成功", timeout=10000)
            act_ctx.close()

            # Activate editor & reviewer via API (same single-use endpoint, no secrets printed)
            for tok, pw in [(tok_ed, ed_pw), (tok_rev, rev_pw)]:
                req = urllib.request.Request(
                    f"{BASE}/api/v2/auth/activate",
                    data=f'{{"token":"{tok}","password":"{pw}"}}'.encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(req, timeout=10) as r:
                    assert r.status == 200

            logout_ui(page)

            # ==================== 3. Dictionary admin: dict CSV error + import + impact + publish + field + schema ====================
            login_ui(page, dict_user, dict_pw)
            page.locator("nav.subNav").get_by_role("button", name="数据字典").click()
            page.wait_for_selector("h1:has-text('数据字典与规范模板')", timeout=10000)
            assert_no_overflow(page, "dict-1440")

            page.get_by_role("button", name="新建字典").click()
            d = page.locator("dialog[open]")
            d.get_by_placeholder("地表类型").fill("地表分类")
            d.get_by_placeholder("land_cover").fill("land_cover")
            d.get_by_role("button", name="创建草稿").click()
            page.wait_for_selector("h1:has-text('地表分类')", timeout=10000)

            bad_csv = tmp / "bad_dict.csv"
            bad_csv.write_text(
                "code,label,aliases,parent_code,sort_order,status,description\n"
                "A,甲,,NO_PARENT,10,ACTIVE,err\n"
                "A,重复,,,20,ACTIVE,dup\n",
                encoding="utf-8",
            )
            good_csv = tmp / "good_dict.csv"
            good_csv.write_text(
                "code,label,aliases,parent_code,sort_order,status,description\n"
                "WATER,水体,湖泊|河流,,10,ACTIVE,自然水域\n"
                "FOREST,林地,树林,,20,ACTIVE,森林植被\n"
                "ROAD,道路,公路,,30,ACTIVE,硬化道路\n",
                encoding="utf-8",
            )
            page.get_by_role("button", name="导入 CSV").click()
            d = page.locator("dialog[open]")
            d.locator('input[type="file"]').set_input_files(str(bad_csv))
            d.get_by_role("button", name="上传并校验导入").click()
            page.wait_for_selector("dialog[open] .error, dialog[open] .alert", timeout=10000)

            # Now valid CSV
            d.locator('input[type="file"]').set_input_files(str(good_csv))
            d.get_by_role("button", name="上传并校验导入").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)
            page.wait_for_selector("text=WATER", timeout=10000)

            # Impact tab
            page.get_by_role("button", name="引用与影响").click()
            page.wait_for_timeout(400)
            shot(page, "05_dict_detail_impact.png")

            # Publish dictionary
            page.get_by_role("button", name="发布前检查").click()
            d = page.locator("dialog[open]")
            d.get_by_placeholder("描述本次新增、改名或停用原因").fill("E2E初始发布")
            d.get_by_role("button", name="确认发布").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)

            # Back to list & capture dictionary overview
            page.get_by_role("button", name="返回字典列表").click()
            page.wait_for_selector("text=land_cover", timeout=10000)
            shot(page, "04_dictionary.png")

            # Create field bound to dictionary
            page.get_by_role("button", name="字段定义").click()
            page.get_by_role("button", name="新建字段").click()
            d = page.locator("dialog[open]")
            d.get_by_placeholder("category").fill("class_code")
            d.get_by_placeholder("地物类别").fill("分类编码")
            sel_dict = d.locator("select").last
            opts = sel_dict.locator("option").all_inner_texts()
            for idx, txt in enumerate(opts):
                if "land_cover" in txt or "地表分类" in txt:
                    sel_dict.select_option(index=idx)
                    break
            d.get_by_role("button", name="保存字段").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)

            # Create & publish schema template
            page.get_by_role("button", name="数据集模板").click()
            page.get_by_role("button", name="新建模板").click()
            d = page.locator("dialog[open]")
            d.get_by_placeholder("地表分类标注模板").fill("遥感分类模板")
            d.get_by_placeholder("land-cover-tpl").fill("rs-cls-tpl")
            chk = d.locator('input[type="checkbox"]')
            if chk.count() > 0:
                chk.first.check()
            d.get_by_role("button", name="创建模板").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)
            pub_tpl_btn = page.get_by_role("button", name="发布模板")
            if pub_tpl_btn.count() > 0:
                pub_tpl_btn.first.click()
                page.wait_for_timeout(500)

            logout_ui(page)

            # ==================== 4. Editor: catalog, create DS, upload CSV + preview, edit card, diff, submit ====================
            login_ui(page, ed_user, ed_pw)
            page.wait_for_selector("h1:has-text('数据集目录')", timeout=10000)
            assert_no_overflow(page, "catalog-1440")

            page.get_by_role("button", name="新建数据集").click()
            d = page.locator("dialog[open]")
            d.get_by_placeholder("例如 城市地表调查").fill("地表覆盖E2E样本")
            page.wait_for_timeout(400)
            assert "/" in d.locator(".slugRow input").first.input_value(), "Expected auto-generated slug"
            # Pick dictionary tag chip + add custom tag
            chip = d.locator("button.tagChip", has_text="高质量基准")
            if chip.count() > 0:
                chip.first.click()
            d.get_by_placeholder("输入自定义标签后点击添加").fill("AI4S")
            d.get_by_role("button", name="添加标签", exact=True).click()
            # Fill summary & Markdown README
            tas = d.locator("textarea")
            if tas.count() > 0:
                tas.nth(0).fill("用于端到端验收的合成地表覆盖数据")
            if tas.count() > 1:
                tas.nth(1).fill("# 地表覆盖样本说明\n\n## 字段表\n| 字段 | 含义 |\n|---|---|\n| sample_id | 样本唯一编号 |\n| class_code | 分类编码 |\n")
            shot(page, "15_create_modal_v21.png")
            d.get_by_role("button", name="创建草稿").click()
            page.wait_for_selector("h1:has-text('地表覆盖E2E样本')", timeout=10000)

            # Upload 25-row CSV -> verify preview modal
            rows_csv = tmp / "train.csv"
            lines = ["sample_id,class_code,score"]
            for i in range(1, 26):
                cls = ["WATER", "FOREST", "ROAD"][i % 3]
                lines.append(f"S{i:03d},{cls},{(i % 10) / 10:.2f}")
            rows_csv.write_text("\n".join(lines) + "\n", encoding="utf-8")

            page.get_by_role("button", name="上传文件").click()
            d = page.locator("dialog[open]")
            d.locator('input[type="file"]').set_input_files(str(rows_csv))
            d.get_by_role("button", name="上传并检查").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=15000)
            page.wait_for_selector("text=train.csv", timeout=10000)
            shot(page, "07_dataset_detail.png")

            # README Markdown tab & inline edit
            page.get_by_role("button", name="说明文档").click()
            page.wait_for_selector("h1:has-text('地表覆盖样本说明')", timeout=10000)
            page.get_by_role("button", name="编辑说明文档").click()
            doc_ta = page.get_by_label("数据集说明文档编辑器")
            doc_ta.fill(doc_ta.input_value() + "\n- 已通过 E2E 修订验证\n")
            page.get_by_role("button", name="保存说明文档").click()
            page.wait_for_selector("text=已通过 E2E 修订验证", timeout=10000)
            shot(page, "16_readme_doc.png")

            # Lineage & AI Explorer tab
            page.get_by_role("button", name="血缘与 AI 探索").click()
            page.get_by_role("button", name="执行 AI 探索查询").click()
            page.wait_for_selector("text=命中", timeout=10000)
            shot(page, "17_ai_explore_lineage.png")

            # Preview modal (20 rows)
            page.get_by_role("button", name="文件与预览").click()
            page.locator("button.textLink.inline", has_text="train.csv").click()
            page.wait_for_selector("dialog[open] table", timeout=10000)
            shot(page, "08_preview_modal.png")
            page.locator("dialog[open]").get_by_role("button", name="关闭").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=5000)

            # Diff tab
            page.get_by_role("button", name="版本对比").click()
            page.wait_for_timeout(400)
            shot(page, "09_diff_tab.png")

            # Submit for review
            page.get_by_role("button", name="提交审核").click()
            page.wait_for_selector("text=待审核", timeout=10000)

            # AI Governance Hub — test Mode 1 (derived dataset) & Mode 2 (subject master dataset)
            page.locator("nav.subNav").get_by_role("button", name="AI 治理").click()
            page.wait_for_selector("h1:has-text('AI 数据治理与主数据中心')", timeout=10000)
            page.get_by_role("button", name="发起派生数据集治理").click()
            dg1 = page.locator("dialog[open]")
            dg1.get_by_placeholder("例如 多源融合观测集").fill("E2E多源派生汇总集")
            for idx_cb in range(min(2, dg1.locator(".fieldChecklist input[type='checkbox']").count())):
                dg1.locator(".fieldChecklist input[type='checkbox']").nth(idx_cb).check()
            dg1.get_by_role("button", name="创建治理任务").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=15000)
            page.wait_for_selector("text=E2E多源派生汇总集", timeout=10000)

            page.get_by_role("button", name="构建主题主数据集").click()
            dg2 = page.locator("dialog[open]")
            dg2.get_by_placeholder("例如 受试者主数据集").fill("E2E受试者主数据集")
            dg2.locator(".fieldChecklist input[type='checkbox']").first.check()
            dg2.get_by_placeholder("如 subject_id 或 device_id").fill("sample_id")
            dg2.get_by_role("button", name="创建治理任务").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=15000)
            page.wait_for_selector("text=E2E受试者主数据集", timeout=10000)
            assert_no_overflow(page, "governance-1440")
            shot(page, "18_ai_governance.png")

            # Back to catalog
            page.locator("nav.subNav").get_by_role("button", name="数据集目录").click()
            page.wait_for_selector("h1:has-text('数据集目录')", timeout=10000)
            shot(page, "06_catalog.png")

            # Transfers & 4-tier Data Lake diagram
            page.locator("nav.subNav").get_by_role("button", name="我的传输").click()
            page.wait_for_selector("h1:has-text('我的传输')", timeout=10000)
            assert_no_overflow(page, "transfers-1440")
            shot(page, "10_transfers_lake.png")

            # SDK & CLI Help
            page.locator("nav.subNav").get_by_role("button", name="客户端与帮助").click()
            page.wait_for_selector("h1:has-text('客户端 SDK')", timeout=10000)
            assert_no_overflow(page, "sdk-1440")
            shot(page, "11_sdk_help.png")

            logout_ui(page)

            # ==================== 5. Reviewer: reject -> editor resubmit -> publish v1 -> fork/publish v2 -> withdraw v2 -> archive/restore -> audit ====================
            login_ui(page, rev_user, rev_pw)
            page.locator("nav.subNav").get_by_role("button", name="待审核").click()
            page.wait_for_selector("h1:has-text('待审核队列')", timeout=10000)
            page.locator("text=地表覆盖E2E样本").first.click()
            page.wait_for_selector("h1:has-text('地表覆盖E2E样本')", timeout=10000)

            # Reject with reason
            page.get_by_role("button", name="退回修改").click()
            d = page.locator("dialog[open]")
            d.locator("textarea").fill("请补充样本采集时间说明")
            d.get_by_role("button", name="确认退回").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)
            page.wait_for_selector("text=草稿", timeout=10000)
            logout_ui(page)

            # Editor resubmits
            login_ui(page, ed_user, ed_pw)
            page.locator("text=地表覆盖E2E样本").first.click()
            page.wait_for_selector("button:has-text('提交审核')", timeout=10000)
            page.get_by_role("button", name="提交审核").click()
            page.wait_for_selector("text=待审核", timeout=10000)
            logout_ui(page)

            # Reviewer publishes v1 (accept native confirm)
            login_ui(page, rev_user, rev_pw)
            page.locator("nav.subNav").get_by_role("button", name="待审核").click()
            page.locator("text=地表覆盖E2E样本").first.click()
            page.once("dialog", lambda dlg: dlg.accept())
            page.get_by_role("button", name="审核发布").click()
            page.wait_for_selector("text=已发布", timeout=10000)
            logout_ui(page)

            # Editor forks v2 & submits
            login_ui(page, ed_user, ed_pw)
            page.locator("text=地表覆盖E2E样本").first.click()
            page.get_by_role("button", name="新建版本").click()
            page.wait_for_selector("button:has-text('提交审核')", timeout=10000)
            page.get_by_role("button", name="提交审核").click()
            page.wait_for_selector("text=待审核", timeout=10000)
            logout_ui(page)

            # Reviewer publishes v2 -> withdraws v2 -> archives & restores -> inspects audit log
            login_ui(page, rev_user, rev_pw)
            page.locator("nav.subNav").get_by_role("button", name="待审核").click()
            page.locator("text=地表覆盖E2E样本").first.click()
            page.once("dialog", lambda dlg: dlg.accept())
            page.get_by_role("button", name="审核发布").click()
            page.wait_for_selector("text=已发布", timeout=10000)

            page.get_by_role("button", name="撤回版本").click()
            d = page.locator("dialog[open]")
            d.locator("textarea").fill("质检复核撤回 v2")
            d.get_by_role("button", name="确认撤回").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)
            page.wait_for_selector("text=已撤回", timeout=10000)

            # Verify Range 206 through Nginx using browser cookies!
            cookies = ctx.cookies()
            ck_header = "; ".join(f"{c['name']}={c['value']}" for c in cookies)
            ws_id = page.evaluate("() => null")
            # Query /api/v2/me for ws_id & find dataset v1 asset
            def api_get(path: str):
                r = urllib.request.Request(BASE + path, headers={"Cookie": ck_header})
                with urllib.request.urlopen(r, timeout=15) as resp:
                    return resp.read()
            import json
            me_data = json.loads(api_get("/api/v2/me"))
            r_wid = me_data["workspaces"][0]["id"]
            ds_list = json.loads(api_get(f"/api/v2/workspaces/{r_wid}/datasets"))
            ds_item = next(x for x in ds_list if x["title"] == "地表覆盖E2E样本")
            ds_meta = json.loads(api_get(f"/api/v2/workspaces/{r_wid}/datasets/{ds_item['dataset_id']}"))
            v1 = next(v for v in ds_meta["versions"] if v["number"] == 1)
            assert ds_meta["dataset"]["default_revision_id"] == v1["id"], "default pointer must roll back to v1"
            mf = json.loads(api_get(f"/api/v2/workspaces/{r_wid}/datasets/{ds_item['dataset_id']}/revisions/{v1['id']}/manifest"))
            aid = mf["files"][0]["id"]
            rg_req = urllib.request.Request(
                f"{BASE}/api/v2/workspaces/{r_wid}/datasets/{ds_item['dataset_id']}/revisions/{v1['id']}/files/{aid}/content",
                headers={"Cookie": ck_header, "Range": "bytes=0-31"},
            )
            with urllib.request.urlopen(rg_req, timeout=15) as rg_resp:
                assert rg_resp.status == 206, f"Expected Range 206 through Nginx, got {rg_resp.status}"
                assert len(rg_resp.read()) == 32

            # Archive & restore
            page.once("dialog", lambda dlg: dlg.accept())
            page.get_by_role("button", name="归档", exact=True).click()
            page.wait_for_selector("button:has-text('恢复')", timeout=10000)
            page.once("dialog", lambda dlg: dlg.accept())
            page.get_by_role("button", name="恢复", exact=True).click()
            page.wait_for_selector("button:has-text('归档'):not(:has-text('归档库'))", timeout=10000)

            # Audit log
            page.locator("nav.subNav").get_by_role("button", name="审计日志").click()
            page.wait_for_selector("h1:has-text('审计日志')", timeout=10000)
            assert_no_overflow(page, "audit-1440")
            shot(page, "12_review_audit.png")

            # ==================== 6. Mobile 390x844 checks ====================
            page.set_viewport_size({"width": 390, "height": 844})
            page.locator("nav.subNav").get_by_role("button", name="数据集目录").click()
            page.wait_for_selector("h1:has-text('数据集目录')", timeout=10000)
            assert_no_overflow(page, "catalog-390")
            shot(page, "14_mobile_catalog.png")

            logout_ui(page)
            assert_no_overflow(page, "login-390")
            shot(page, "13_mobile_login.png")

            ctx.close()
            browser.close()

        assert not errors, "Browser errors detected:\n" + "\n".join(errors)
        print(f"V2_E2E_UI_PASS: {len(list(SHOT_DIR.glob('*.png')))} screenshots saved to {SHOT_DIR}")
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    main()
