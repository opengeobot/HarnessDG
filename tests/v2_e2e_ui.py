#!/usr/bin/env python3
"""HarnessDG V2.1 live headed Playwright comprehensive click-through E2E suite.

Targets http://127.0.0.1:52023 (or DG_E2E_URL).
Reads DG_BOOTSTRAP_ADMIN_USER / DG_BOOTSTRAP_ADMIN_PASSWORD from env.
NEVER prints passwords, session cookies, CSRF tokens, or invite/reset tokens.
NEVER captures screenshots while a one-time invite/reset link modal is open.
"""
from __future__ import annotations

import json
import os
import re
import secrets
import shutil
import tempfile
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
    page.wait_for_timeout(350)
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
        for f in SHOT_DIR.glob("*.png"):
            f.unlink()

        with sync_playwright() as p:
            headless = os.environ.get("DG_HEADLESS", "0") == "1"
            browser = p.chromium.launch(headless=headless)

            ctx: BrowserContext = browser.new_context(
                viewport={"width": 1440, "height": 900},
                permissions=["clipboard-read", "clipboard-write"],
            )
            page = ctx.new_page()
            page.set_default_timeout(15000)
            watch_errors(page, errors)

            # ==================== 1. Login page ====================
            page.goto(BASE, wait_until="networkidle")
            assert_no_overflow(page, "login-1440")

            # Password eye toggle
            pw_box = page.get_by_placeholder("请输入密码")
            pw_box.fill("temp_check_123")
            assert pw_box.get_attribute("type") == "password"
            toggle = page.locator("button.pwdToggle")
            if toggle.count() > 0:
                toggle.first.click()
                assert pw_box.get_attribute("type") == "text"
                toggle.first.click()
                assert pw_box.get_attribute("type") == "password"

            # Wrong creds unified error
            page.get_by_placeholder("请输入用户名").fill("nonexistent_user")
            pw_box.fill("wrong_pass_123")
            page.get_by_role("button", name="登录").click()
            page.wait_for_selector("text=账号或密码不正确", timeout=10000)
            shot(page, "01_login.png")

            # Forgot password dialog
            page.locator("button.textLink", has_text="忘记密码").click()
            page.wait_for_selector("dialog[open]", timeout=5000)
            page.locator("dialog[open]").get_by_role("button").last.click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=5000)

            # Super Admin login — verify ALL 9 tabs are visible
            page.get_by_placeholder("请输入用户名").fill(ADMIN_USER)
            page.get_by_placeholder("请输入密码").fill(ADMIN_PW)
            page.get_by_role("button", name="登录").click()
            page.wait_for_selector("header.topBar", timeout=15000)
            for tab_name in ["数据集目录", "AI 治理", "我的传输", "待审核", "数据字典", "归档库", "审计日志", "系统管理", "客户端与帮助"]:
                assert page.locator("nav.subNav").get_by_role("button", name=tab_name).count() >= 1, (
                    f"Super admin missing tab: {tab_name}"
                )

            # ==================== 2. Existing Published Dataset (乡村道路场景标注) — ModelScope Intro ====================
            page.wait_for_selector("h1:has-text('数据集目录')", timeout=10000)
            switch_workspace(page, "默认工作区")
            page.wait_for_selector("text=乡村道路场景标注", timeout=10000)
            page.locator("text=乡村道路场景标注").first.click()
            page.wait_for_selector("h1:has-text('乡村道路场景标注')", timeout=10000)
            page.wait_for_selector("#intro-structure", timeout=10000)

            # Default active tab MUST be 数据集介绍
            assert page.locator("nav.tabs button.active", has_text="数据集介绍").count() == 1, (
                "Default tab on Dataset Detail Page must be 数据集介绍"
            )
            # Auto-generated structured overview sections
            for expected_text in ["自动结构化介绍", "一、数据集概述", "数据规模与目录结构", "快速使用与代码接入", "数据来源、授权与引用", "@dataset{"]:
                assert page.locator(f"text={expected_text}").count() >= 1, (
                    f"Missing expected intro section on 乡村道路场景标注: {expected_text}"
                )
            # Header tag strip pills visible
            tag_strip = page.locator(".headerTagStrip").inner_text()
            for pill in ["多模态", "地物识别", "仅供内部演示"]:
                assert pill in tag_strip, f"Missing header pill {pill!r} in {tag_strip!r}"
            # Copy slug button
            page.locator(".pageHead").get_by_role("button", name="复制标识").click()
            page.wait_for_timeout(150)

            # Usage snippet tabs & copy buttons
            usage_sec = page.locator("#intro-usage")
            usage_sec.get_by_role("button", name="CLI (hdg)").click()
            assert "hdg pull" in usage_sec.locator("pre.cmdBlock").inner_text()
            usage_sec.get_by_role("button", name="AI 探索 API").click()
            assert "/ai/datasets/" in usage_sec.locator("pre.cmdBlock").inner_text()
            usage_sec.get_by_role("button", name="复制代码").click()
            usage_sec.get_by_role("button", name="Python SDK").click()
            assert "HarnessDGClient" in usage_sec.locator("pre.cmdBlock").inner_text()

            # Citation BibTeX copy
            page.locator("#intro-citation").get_by_role("button", name="复制 BibTeX").click()

            # Right sidebar TOC jump link click
            page.locator(".tocCard button.tocLink", has_text="数据规模与目录结构").click()
            page.wait_for_timeout(200)
            # Scroll back to top before full-page screenshot
            page.evaluate("window.scrollTo(0, 0)")
            assert_no_overflow(page, "existing-dataset-intro-1440")
            shot(page, "07a_existing_dataset_intro.png")

            # SDK command modal open/close
            page.locator(".pageHead").get_by_role("button", name="SDK 命令").click()
            page.wait_for_selector("dialog[open]:has-text('CLI / SDK 命令')", timeout=5000)
            page.locator("dialog[open] button.primary", has_text="关闭").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=5000)

            # Mobile 390x844 on 乡村道路场景标注 数据集介绍
            page.set_viewport_size({"width": 390, "height": 844})
            page.wait_for_timeout(250)
            assert_no_overflow(page, "existing-dataset-intro-390")
            shot(page, "14b_mobile_dataset_intro.png")
            page.set_viewport_size({"width": 1440, "height": 900})
            page.wait_for_timeout(200)

            # Click "浏览数据文件" in right sidebar -> verify switches to 数据文件与预览 and preview works
            page.locator(".sideActionStack").get_by_role("button", name="浏览数据文件").click()
            assert page.locator("nav.tabs button.active", has_text="数据文件与预览").count() == 1
            page.locator("button.textLink.inline", has_text="train.csv").first.click()
            page.wait_for_selector("dialog[open] table", timeout=10000)
            page.locator("dialog[open] button.icon[aria-label='关闭']").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=5000)

            # ==================== 3. Admin tab: create workspace + 3 users ====================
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

            # ==================== 4. Super admin full-permission lifecycle ====================
            page.locator("nav.subNav").get_by_role("button", name="数据集目录").click()
            page.wait_for_selector("h1:has-text('数据集目录')", timeout=10000)
            page.get_by_role("button", name="新建数据集").click()
            d_sa = page.locator("dialog[open]")
            d_sa.get_by_placeholder("例如 城市地表调查").fill("超管全权限验证")
            page.wait_for_timeout(400)
            slug_inp = d_sa.locator(".slugRow input").first
            slug_v1 = slug_inp.input_value()
            assert "/" in slug_v1, f"Expected auto-generated slug, got: {slug_v1!r}"
            d_sa.get_by_role("button", name="重新生成", exact=True).click()
            page.wait_for_timeout(400)
            slug_v2 = slug_inp.input_value()
            assert "/" in slug_v2 and slug_v2 != slug_v1, f"Expected regenerated unique slug, got: {slug_v2!r}"
            # Test custom/lock toggle
            d_sa.get_by_role("button", name="自定义", exact=True).click()
            assert slug_inp.get_attribute("readonly") is None
            d_sa.get_by_role("button", name="锁定", exact=True).click()
            assert slug_inp.get_attribute("readonly") is not None
            tas_sa = d_sa.locator("textarea")
            if tas_sa.count() > 0:
                tas_sa.nth(0).fill("验证平台超级管理员拥有全量业务操作权限")
            # Insert standard ModelScope template inside create modal
            d_sa.get_by_role("button", name="插入标准介绍模板").click()
            assert "## 一、数据集概述" in tas_sa.nth(1).input_value()
            d_sa.get_by_role("button", name="创建草稿").click()
            page.wait_for_selector("h1:has-text('超管全权限验证')", timeout=10000)
            # Default lands on 数据集介绍 with rich Markdown
            assert page.locator("nav.tabs button.active", has_text="数据集介绍").count() == 1
            page.wait_for_selector("h2:has-text('一、数据集概述')", timeout=10000)

            # Switch to 数据文件与预览 to upload CSV
            page.locator("nav.tabs").get_by_role("button", name="数据文件与预览").click()
            sa_csv = tmp / "sa_check.csv"
            sa_csv.write_text("id,label\n1,WATER\n2,ROAD\n", encoding="utf-8")
            page.get_by_role("button", name="上传文件").click()
            d_up = page.locator("dialog[open]")
            d_up.locator('input[type="file"]').set_input_files(str(sa_csv))
            d_up.get_by_role("button", name="上传并检查").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=15000)
            page.wait_for_selector("text=sa_check.csv", timeout=10000)

            # Back to 数据集介绍 to verify profile & sample rows render
            page.locator("nav.tabs").get_by_role("button", name="数据集介绍").click()
            page.wait_for_selector("#intro-preview", timeout=10000)

            page.get_by_role("button", name="提交审核").click()
            page.wait_for_selector("button:has-text('审核发布')", timeout=10000)
            page.once("dialog", lambda d: d.accept())
            page.get_by_role("button", name="审核发布").click()
            page.wait_for_selector("text=已发布", timeout=10000)

            # Back to admin to create users
            page.locator("nav.subNav").get_by_role("button", name="系统管理").click()
            page.wait_for_selector("h1:has-text('系统管理')", timeout=10000)

            def create_and_capture_invite(uname: str, dname: str, role_label: str) -> str:
                page.get_by_role("button", name="开通账号").click()
                d = page.locator("dialog[open]")
                d.get_by_placeholder("linchen").fill(uname)
                d.get_by_placeholder("林辰").fill(dname)
                ws_sel = d.locator("select")
                if ws_sel.count() > 0:
                    ws_sel.first.select_option(label=f"{ws_name} ({ws_code})")
                for i in range(d.locator('input[type="checkbox"]').count()):
                    cb = d.locator('input[type="checkbox"]').nth(i)
                    if cb.is_checked():
                        cb.uncheck()
                d.get_by_label(role_label).check()
                d.get_by_role("button", name="创建并生成邀请链接").click()
                page.wait_for_selector("dialog[open] code, dialog[open] input[readonly], dialog[open] pre", timeout=10000)
                link_text = page.locator("dialog[open]").inner_text()
                m = re.search(r"/\?activate=([A-Za-z0-9_-]+)", link_text)
                assert m, "Could not find one-time activation link in dialog"
                tok = m.group(1)
                page.locator("dialog[open] button.primary").click()
                page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)
                return tok

            tok_dict = create_and_capture_invite(dict_user, f"字典管理员_{sfx}", "字典管理员")
            tok_ed = create_and_capture_invite(ed_user, f"数据编辑_{sfx}", "数据编辑")
            tok_rev = create_and_capture_invite(rev_user, f"独立审核员_{sfx}", "审核员")

            # Open & cancel 分配角色 modal on a user row
            assign_btn = page.get_by_role("button", name="分配角色")
            if assign_btn.count() > 0:
                assign_btn.first.click()
                page.wait_for_selector("dialog[open]", timeout=5000)
                page.locator("dialog[open]").get_by_role("button", name="取消").click()
                page.wait_for_selector("dialog[open]", state="hidden", timeout=5000)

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
            act_page.locator("button.primary").click()
            act_page.wait_for_selector("text=密码已设置成功", timeout=10000)
            act_ctx.close()

            # Activate editor & reviewer via API (same single-use endpoint)
            for tok, pw in [(tok_ed, ed_pw), (tok_rev, rev_pw)]:
                req = urllib.request.Request(
                    f"{BASE}/api/v2/auth/activate",
                    data=json.dumps({"token": tok, "password": pw}).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="POST",
                )
                with urllib.request.urlopen(req, timeout=10) as r:
                    assert r.status == 200

            logout_ui(page)

            # ==================== 5. Dictionary admin: CSV error + import + impact + history + publish + field + schema ====================
            login_ui(page, dict_user, dict_pw)
            page.locator("nav.subNav").get_by_role("button", name="数据字典").click()
            page.wait_for_selector("h1:has-text('数据字典与规范模板')", timeout=10000)
            assert_no_overflow(page, "dict-1440")
            # Built-in dictionaries visible
            for builtin_code in ["ds_category", "ds_modality", "ds_tag"]:
                assert page.locator(f"text={builtin_code}").count() >= 1, f"Missing built-in dict {builtin_code}"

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

            d.locator('input[type="file"]').set_input_files(str(good_csv))
            d.get_by_role("button", name="上传并校验导入").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)
            page.wait_for_selector("text=WATER", timeout=10000)

            # Impact tab
            page.get_by_role("button", name="引用与影响").click()
            page.wait_for_timeout(350)
            shot(page, "05_dict_detail_impact.png")

            # Version history tab
            hist_tab = page.get_by_role("button", name="版本历史")
            if hist_tab.count() > 0:
                hist_tab.click()
                page.wait_for_timeout(250)

            # Publish dictionary
            page.get_by_role("button", name="发布前检查").click()
            d = page.locator("dialog[open]")
            d.get_by_placeholder("描述本次新增、改名或停用原因").fill("E2E初始发布")
            d.get_by_role("button", name="确认发布").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)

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

            # ==================== 6. Editor: Rich ModelScope Introduction + all detail tabs + governance ====================
            login_ui(page, ed_user, ed_pw)
            page.wait_for_selector("h1:has-text('数据集目录')", timeout=10000)
            assert_no_overflow(page, "catalog-1440")

            page.get_by_role("button", name="新建数据集").click()
            d = page.locator("dialog[open]")
            d.get_by_placeholder("例如 城市地表调查").fill("地表覆盖E2E样本")
            page.wait_for_timeout(400)
            assert "/" in d.locator(".slugRow input").first.input_value(), "Expected auto-generated slug"
            chip = d.locator("button.tagChip", has_text="高质量基准")
            if chip.count() > 0:
                chip.first.click()
            d.get_by_placeholder("输入自定义标签后点击添加").fill("AI4S")
            d.get_by_role("button", name="添加标签", exact=True).click()
            tas = d.locator("textarea")
            if tas.count() > 0:
                tas.nth(0).fill("用于端到端验收的合成地表覆盖数据集，支持 AI 探索查询与多源治理。")
            if tas.count() > 1:
                rich_md = (
                    "# 地表覆盖样本说明\n\n"
                    "> 面向 AI for Science 科学智能研究的高质量合成地表覆盖基准。\n\n"
                    "## 一、数据背景\n\n"
                    "本数据集包含水体、林地、道路三类典型地物标注，适用于 **语义分割** 与 `AI 探索`。\n\n"
                    "### 核心指标\n"
                    "- 覆盖 3 类典型地物\n"
                    "- 附带 `sample_id` 与置信度评分 `score`\n\n"
                    "## 二、字段表\n\n"
                    "| 字段 | 含义 | 类型 |\n"
                    "|---|---|---|\n"
                    "| `sample_id` | 样本唯一编号 | string |\n"
                    "| `class_code` | 地物分类编码 | enum |\n"
                    "| `score` | 置信度评分 | float |\n\n"
                    "## 三、快速示例\n\n"
                    "```python\n"
                    "print('Hello HarnessDG AI4S')\n"
                    "```\n"
                )
                tas.nth(1).fill(rich_md)
            shot(page, "15_create_modal_v21.png")
            d.get_by_role("button", name="创建草稿").click()
            page.wait_for_selector("h1:has-text('地表覆盖E2E样本')", timeout=10000)

            # Switch to 数据文件与预览 & upload 25-row CSV
            page.locator("nav.tabs").get_by_role("button", name="数据文件与预览").click()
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

            # Preview modal: 20 rows page 1 -> page 2 -> back to page 1
            page.locator("button.textLink.inline", has_text="train.csv").click()
            page.wait_for_selector("dialog[open] table", timeout=10000)
            assert page.locator("dialog[open] tbody tr").count() == 20, "Page 1 must display 20 rows"
            shot(page, "08_preview_modal.png")
            page.locator("dialog[open]").get_by_role("button", name="下一页").click()
            page.wait_for_selector("dialog[open]:has-text('第 2 / 2 页')", timeout=10000)
            page.wait_for_function("() => document.querySelectorAll('dialog[open] tbody tr').length === 5", timeout=10000)
            page.locator("dialog[open]").get_by_role("button", name="上一页").click()
            page.wait_for_selector("dialog[open]:has-text('第 1 / 2 页')", timeout=10000)
            page.wait_for_function("() => document.querySelectorAll('dialog[open] tbody tr').length === 20", timeout=10000)
            page.locator("dialog[open] button.icon[aria-label='关闭']").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=5000)

            # 数据集介绍 tab: verify rich Markdown + column profile + 5-row sample preview + TOC + inline split editor
            page.locator("nav.tabs").get_by_role("button", name="数据集介绍").click()
            page.wait_for_selector("h1:has-text('地表覆盖样本说明')", timeout=10000)
            page.wait_for_selector("#intro-preview", timeout=10000)
            assert page.locator("#intro-preview table.preview tbody tr").count() == 5, "Sample preview should show 5 rows"
            assert page.locator(".tocCard button.tocLink", has_text="一、数据背景").count() >= 1
            assert page.locator(".mdCodeWrap").count() >= 1
            assert page.locator(".mdQuote").count() >= 1

            # Edit README: test 实时预览 + 分屏对照 + AI 自动生成说明 + save
            page.get_by_role("button", name="编辑说明文档").click()
            page.get_by_role("button", name="实时预览").click()
            page.wait_for_selector(".mdPreviewPane h1:has-text('地表覆盖样本说明')", timeout=5000)
            page.get_by_role("button", name="分屏对照").click()
            doc_ta = page.get_by_label("数据集说明文档编辑器")
            doc_ta.fill(doc_ta.input_value() + "\n- 已通过 E2E 修订验证\n")
            page.get_by_role("button", name="保存说明文档").click()
            page.wait_for_selector("text=已通过 E2E 修订验证", timeout=10000)
            page.evaluate("window.scrollTo(0, 0)")
            assert_no_overflow(page, "rich-dataset-intro-1440")
            shot(page, "16_rich_dataset_intro.png")

            # V2.2: One-click AI 自动生成说明 grounded in uploaded data -> human review -> save
            page.get_by_role("button", name="AI 自动生成说明").click()
            page.wait_for_selector(".introDocBody p.callout", timeout=90000)
            ai_notice_txt = page.locator(".introDocBody p.callout").inner_text()
            assert "AI 模型" in ai_notice_txt or "结构化草稿" in ai_notice_txt, f"Unexpected AI notice: {ai_notice_txt!r}"
            ai_ta = page.get_by_label("数据集说明文档编辑器")
            assert len(ai_ta.input_value()) > 100
            ai_ta.fill(ai_ta.input_value() + "\n\n> 人工复核确认：已核验采样字段。\n")
            shot(page, "19_ai_generated_readme.png")
            page.get_by_role("button", name="保存说明文档").click()
            page.wait_for_selector("text=人工复核确认：已核验采样字段", timeout=10000)

            # 血缘与 AI 探索 tab: run filtered + grouped query
            page.locator("nav.tabs").get_by_role("button", name="血缘与 AI 探索").click()
            page.get_by_placeholder("字段名（如 class_code）").fill("class_code")
            page.get_by_placeholder("比较值").fill("WATER")
            page.get_by_placeholder("分组字段（可选）").fill("class_code")
            page.get_by_role("button", name="执行 AI 探索查询").click()
            page.wait_for_selector("text=命中", timeout=10000)
            assert page.locator("text=WATER").count() >= 1
            shot(page, "17_ai_explore_lineage.png")

            # 版本对比 / 质量与字典 / 操作记录 tabs
            page.locator("nav.tabs").get_by_role("button", name="版本对比").click()
            page.wait_for_selector("text=新增文件", timeout=10000)
            shot(page, "09_diff_tab.png")

            page.locator("nav.tabs").get_by_role("button", name="质量与字典").click()
            page.wait_for_selector("text=发布门槛与质量检查", timeout=10000)

            page.locator("nav.tabs").get_by_role("button", name="操作记录").click()
            page.wait_for_selector("table", timeout=10000)

            # Edit card modal
            page.get_by_role("button", name="编辑卡片").click()
            d_card = page.locator("dialog[open]")
            d_card.get_by_placeholder("简述本版修改内容").fill("E2E验证卡片与说明文档")
            d_card.get_by_role("button", name="保存修改").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)

            # Submit for review
            page.get_by_role("button", name="提交审核").click()
            page.wait_for_selector("text=待审核", timeout=10000)

            # Catalog filters, sort, state tabs & pagination
            page.locator("nav.subNav").get_by_role("button", name="数据集目录").click()
            page.wait_for_selector("h1:has-text('数据集目录')", timeout=10000)
            page.get_by_label("搜索数据集").fill("地表覆盖")
            page.wait_for_selector("text=地表覆盖E2E样本", timeout=5000)
            page.get_by_label("搜索数据集").fill("")
            page.get_by_label("标签").wait_for(state="visible", timeout=5000)
            page.get_by_label("排序").select_option("rows")
            page.get_by_label("排序").select_option("updated")
            page.locator("nav.tabs").get_by_role("button", name="待审核").click()
            page.wait_for_selector("text=地表覆盖E2E样本", timeout=5000)
            page.locator("nav.tabs").get_by_role("button", name="全部").click()
            page.wait_for_selector(".paginationBar", timeout=10000)
            shot(page, "06_catalog.png")

            # ==================== V2.2 & V2.3 AI Governance Hub (5 sub-tabs) ====================
            page.locator("nav.subNav").get_by_role("button", name="AI 治理").click()
            page.wait_for_selector("h1:has-text('AI 数据治理与主数据中心')", timeout=10000)

            # 0) V2.3 4-Step No-Code AI Multimodal ETL Studio + Multi-Dimensional DatasetPicker
            page.wait_for_selector("button.etlStepTab:has-text('1. 选源与智能探查')", timeout=10000)
            page.wait_for_selector(".dsPicker", timeout=10000)
            page.wait_for_selector(".dsPicker .paginationBar", timeout=10000)
            # Test real non-empty empty-result search + reset flow
            page.get_by_label("筛选源数据集名称").fill("__NO_SUCH_DATASET_XYZ__")
            page.wait_for_selector("text=未找到符合筛选条件的源数据集", timeout=10000)
            page.locator(".dsPicker").get_by_role("button", name="清除筛选").click()
            page.wait_for_selector(".dsPickerRow", timeout=10000)
            # Test real modality filter + fuzzy search + check chip persistence
            page.get_by_label("按模态筛选源数据集").select_option(label="表格")
            page.wait_for_selector(".dsPickerRow", timeout=10000)
            page.get_by_label("按模态筛选源数据集").select_option("")
            page.get_by_label("筛选源数据集名称").fill("地表覆盖")
            page.wait_for_selector(".dsPickerRow:has-text('地表覆盖E2E样本')", timeout=10000)
            page.locator(".dsPicker .fieldChecklist input[type='checkbox']").first.check()
            page.wait_for_selector(".dsPickerChip", timeout=5000)
            # If the row exposes a clickable tag badge, verify tag filtering works too
            tag_btn = page.locator(".dsPickerTagBtn")
            if tag_btn.count() > 0:
                chosen_tag = tag_btn.first.inner_text().strip()
                tag_btn.first.click()
                page.wait_for_function(
                    "(t) => document.querySelector(\"select[aria-label='按标签筛选源数据集']\").value === t",
                    arg=chosen_tag,
                    timeout=5000,
                )
            assert_no_overflow(page, "etl-picker-filtered-1440")
            shot(page, "30_dataset_picker_filtered.png")
            page.locator(".dsPicker").get_by_role("button", name="重置筛选").click()
            page.wait_for_selector(".dsPickerRow", timeout=10000)
            # Confirm cross-filter selected chip persists!
            assert page.locator(".dsPickerChip").count() >= 1, "Selected dataset chip must persist after resetting filters"

            page.locator(".recipeCard").first.click()
            page.get_by_role("button", name="智能探查多模态数据").click()
            page.wait_for_selector("h2:has-text('多模态探查与质量诊断结果')", timeout=20000)
            assert_no_overflow(page, "etl-step1-1440")
            shot(page, "26_etl_studio_inspect.png")

            page.get_by_role("button", name="下一步：编排加工步骤").click()
            page.wait_for_selector("h2:has-text('可视化零代码加工步骤链')", timeout=10000)
            page.get_by_placeholder("例如：帮我清理多余空格").fill("清理多余空白、过滤空行、脱敏敏感信息并去重")
            page.get_by_role("button", name="AI 生成加工流水线").click()
            page.wait_for_selector("button:has-text('试运行预览（不落库）'):not([disabled])", timeout=45000)
            page.wait_for_selector(".etlStepCard", timeout=10000)
            assert_no_overflow(page, "etl-step2-1440")
            shot(page, "27_etl_studio_plan.png")

            page.get_by_role("button", name="试运行预览（不落库）").click()
            page.wait_for_selector("h2:has-text('治理前后质量评分对比')", timeout=30000)
            assert_no_overflow(page, "etl-step3-1440")
            shot(page, "28_etl_studio_preview.png")

            page.get_by_role("button", name="质量满意，前往确认落库").click()
            page.wait_for_selector("h2:has-text('确认执行并生成规范高质量数据集')", timeout=10000)
            page.get_by_placeholder("如 多模态高质量观测集_v1").fill("E2E零代码ETL高质量集")
            page.get_by_role("button", name="确认执行并生成规范数据集").click()
            page.wait_for_selector("h2:has-text('规范高质量数据集已生成')", timeout=60000)
            assert_no_overflow(page, "etl-step4-1440")
            shot(page, "29_etl_studio_done.png")

            # 1) LLM & Engine status tab — verify masked key & live connectivity test
            page.locator("nav.govSubTabs").get_by_role("button", name="大模型与引擎").click()
            page.wait_for_selector("text=大模型配置与连通性检测", timeout=10000)
            page.wait_for_selector("text=API Key（脱敏）", timeout=10000)
            raw_llm_key = os.environ.get("DG_LLM_API_KEY", "")
            body_text = page.locator("main").inner_text()
            if raw_llm_key:
                assert raw_llm_key not in body_text, "RAW LLM API KEY EXPOSED IN UI!"
            assert "****" in body_text
            page.get_by_role("button", name="测试大模型连通性").click()
            page.wait_for_selector("text=连通成功", timeout=30000)
            assert_no_overflow(page, "llm-status-1440")
            shot(page, "20_llm_engine_status.png")

            # 2) Master Data Modeling (MDM) tab — inspect built-ins, create model, publish v1, fork v2
            page.locator("nav.govSubTabs").get_by_role("button", name="主数据建模 (MDM)").click()
            page.wait_for_selector("text=subject_master", timeout=10000)
            page.wait_for_selector("text=device_master", timeout=10000)
            page.get_by_role("button", name="新建主数据模型").click()
            dm = page.locator("dialog[open]")
            dm.get_by_placeholder("如 生物标本主数据模型").fill("E2E观测样本模型")
            dm.get_by_placeholder("如 specimen_master").fill(f"e2e_spec_{sfx}")
            dm.get_by_role("button", name="创建模型草稿 v1").click()
            page.wait_for_selector("h1:has-text('E2E观测样本模型')", timeout=10000)
            page.get_by_role("button", name="AI 辅助生成属性").click()
            page.wait_for_selector("p.callout", timeout=45000)
            page.get_by_role("button", name="保存草稿").click()
            page.wait_for_selector("text=已保存 v1 草稿", timeout=10000)
            page.get_by_role("button", name="发布此版本").click()
            dp = page.locator("dialog[open]")
            dp.get_by_role("button", name="确认发布").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)
            page.wait_for_selector("text=已发布主数据模型", timeout=10000)
            page.get_by_role("button", name="派生新版本").click()
            page.wait_for_selector("text=已派生新草稿版本 v2", timeout=10000)
            assert_no_overflow(page, "mdm-detail-1440")
            shot(page, "21_master_data_models.png")

            # 3) Governance SKILL library tab — verify 4 platform skills, create custom SKILL, test pagination
            page.locator("nav.govSubTabs").get_by_role("button", name="治理技能库 (SKILL)").click()
            page.wait_for_selector("text=multi-source-clean-dedup", timeout=10000)
            page.wait_for_selector("text=mdm-subject-golden-record", timeout=10000)
            page.get_by_role("button", name="新建治理 SKILL").click()
            ds = page.locator("dialog[open]")
            ds.get_by_placeholder("如 多中心临床表型对齐治理").fill("E2E自定义清洗技能")
            ds.get_by_placeholder("如 clinical-harmonize").fill(f"e2e-clean-{sfx}")
            ds.get_by_role("button", name="保存 SKILL").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)
            page.wait_for_selector("text=E2E自定义清洗技能", timeout=10000)
            page.wait_for_selector(".paginationBar", timeout=10000)
            page.locator(".paginationBar").get_by_label("每页条数").select_option("6")
            page.wait_for_function("() => document.querySelectorAll('.skillCard').length === 6", timeout=10000)
            page.locator(".paginationBar").get_by_role("button", name="下一页").click()
            page.wait_for_selector(".paginationBar button.active:has-text('2')", timeout=10000)
            page.locator(".paginationBar").get_by_label("每页条数").select_option("12")
            page.wait_for_selector(".paginationBar button.active:has-text('1')", timeout=10000)
            assert_no_overflow(page, "skills-1440")
            shot(page, "22_governance_skills.png")

            # 4) Governance Task Maintenance tab — Mode 1 & Mode 2 (bound to MDM + SKILL + DatasetPicker)
            page.locator("nav.govSubTabs").get_by_role("button", name="治理任务维护").click()
            page.wait_for_selector("button:has-text('发起派生数据集治理')", timeout=10000)

            page.get_by_role("button", name="发起派生数据集治理").click()
            dg1 = page.locator("dialog[open]")
            dg1.wait_for(state="visible", timeout=5000)
            dg1.locator(".dsPickerRow input[type='checkbox']").first.wait_for(state="visible", timeout=10000)
            dg1.get_by_placeholder("例如 多源融合观测集").fill("E2E多源派生汇总集")
            for idx_cb in range(min(2, dg1.locator(".dsPickerRow input[type='checkbox']").count())):
                dg1.locator(".dsPickerRow input[type='checkbox']").nth(idx_cb).check()
            dg1.get_by_role("button", name="创建治理任务").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=90000)
            page.wait_for_selector("text=E2E多源派生汇总集", timeout=10000)
            callout_text = page.locator("p.callout").inner_text()
            assert "已完成" in callout_text and "SUCCEEDED" not in callout_text, (
                f"Expected localized governance toast, got: {callout_text!r}"
            )

            page.get_by_role("button", name="构建主题主数据集").click()
            dg2 = page.locator("dialog[open]")
            dg2.locator(".dsPickerRow input[type='checkbox']").first.wait_for(state="visible", timeout=10000)
            dg2.get_by_placeholder("例如 受试者黄金主数据集").fill("E2E受试者主数据集")
            dg2.locator(".dsPickerRow input[type='checkbox']").first.check()
            dg2.get_by_role("button", name="创建治理任务").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=90000)
            page.wait_for_selector("text=E2E受试者主数据集", timeout=10000)
            page.wait_for_selector(".paginationBar", timeout=10000)
            assert_no_overflow(page, "governance-1440")
            shot(page, "18_ai_governance.png")

            # Open task detail modal & inspect AI execution trace
            page.locator("table tbody tr").first.get_by_role("button", name="详情").click()
            page.wait_for_selector("dialog[open]:has-text('AI 执行轨迹')", timeout=10000)
            shot(page, "23_governance_job_detail.png")
            page.locator("dialog[open] button.primary", has_text="关闭").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=5000)

            # Test clone -> cancel -> delete on task maintenance table
            page.locator("table tbody tr").first.get_by_role("button", name="复制").click()
            page.wait_for_selector("text=已复制生成新草稿任务", timeout=10000)
            page.once("dialog", lambda dlg: dlg.accept())
            page.locator("table tbody tr").first.get_by_label("取消任务").click()
            page.wait_for_selector("text=已取消任务", timeout=10000)
            page.once("dialog", lambda dlg: dlg.accept())
            page.locator("table tbody tr").first.get_by_label("删除任务").click()
            page.wait_for_selector("text=已删除任务", timeout=10000)

            # Click target dataset link from governance job table -> verify upstream lineage on 数据集介绍
            target_link = page.locator("table tbody tr").first.locator("button.textLink").first
            target_link.click()
            page.wait_for_selector("#intro-citation", timeout=10000)
            assert page.locator("text=上游血缘来源").count() >= 1 or page.locator(".lineageMini").count() >= 1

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

            # ==================== 7. Reviewer: reject -> resubmit -> publish v1 -> fork & edit intro v2 -> publish v2 -> withdraw -> Range 206 -> archive/restore -> audit ====================
            login_ui(page, rev_user, rev_pw)
            page.locator("nav.subNav").get_by_role("button", name="待审核").click()
            page.wait_for_selector("h1:has-text('待审核队列')", timeout=10000)
            page.locator("text=地表覆盖E2E样本").first.click()
            page.wait_for_selector("h1:has-text('地表覆盖E2E样本')", timeout=10000)

            page.get_by_role("button", name="退回修改").click()
            d = page.locator("dialog[open]")
            d.locator("textarea").fill("请补充样本采集时间说明")
            d.get_by_role("button", name="确认退回").click()
            page.wait_for_selector("dialog[open]", state="hidden", timeout=10000)
            page.wait_for_selector("text=草稿", timeout=10000)
            logout_ui(page)

            login_ui(page, ed_user, ed_pw)
            page.locator("text=地表覆盖E2E样本").first.click()
            page.wait_for_selector("button:has-text('提交审核')", timeout=10000)
            page.get_by_role("button", name="提交审核").click()
            page.wait_for_selector("text=待审核", timeout=10000)
            logout_ui(page)

            login_ui(page, rev_user, rev_pw)
            page.locator("nav.subNav").get_by_role("button", name="待审核").click()
            page.locator("text=地表覆盖E2E样本").first.click()
            page.once("dialog", lambda dlg: dlg.accept())
            page.get_by_role("button", name="审核发布").click()
            page.wait_for_selector("text=已发布", timeout=10000)
            logout_ui(page)

            # Editor clicks "派生新版本并编辑说明" directly on published v1 数据集介绍!
            login_ui(page, ed_user, ed_pw)
            page.locator("text=地表覆盖E2E样本").first.click()
            page.wait_for_selector("nav.tabs button.active:has-text('数据集介绍')", timeout=10000)
            page.get_by_role("button", name="派生新版本并编辑说明").click()
            # Should fork v2 AND automatically open Markdown editor
            page.wait_for_selector("textarea[aria-label='数据集说明文档编辑器']", timeout=10000)
            assert "v2 · 草稿" in page.get_by_label("选择版本").inner_text()
            page.once("dialog", lambda dlg: dlg.accept())
            page.get_by_role("button", name="套用 ModelScope 风格模板").click()
            page.wait_for_timeout(200)
            assert "## 七、引用方式 (Citation)" in page.get_by_label("数据集说明文档编辑器").input_value()
            page.get_by_role("button", name="保存说明文档").click()
            page.wait_for_selector("h2:has-text('七、引用方式 (Citation)')", timeout=10000)
            page.get_by_role("button", name="提交审核").click()
            page.wait_for_selector("text=待审核", timeout=10000)
            logout_ui(page)

            # Reviewer publishes v2 -> withdraws v2 -> verifies pointer rollback & Range 206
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

            cookies = ctx.cookies()
            ck_header = "; ".join(f"{c['name']}={c['value']}" for c in cookies)

            def api_get(path: str):
                r = urllib.request.Request(BASE + path, headers={"Cookie": ck_header})
                with urllib.request.urlopen(r, timeout=15) as resp:
                    return resp.read()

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

            # Archive -> verify in 归档库 -> open -> restore
            page.once("dialog", lambda dlg: dlg.accept())
            page.get_by_role("button", name="归档", exact=True).click()
            page.wait_for_selector("button:has-text('恢复')", timeout=10000)

            page.locator("nav.subNav").get_by_role("button", name="归档库").click()
            page.wait_for_selector("h1:has-text('归档库')", timeout=10000)
            page.locator("text=地表覆盖E2E样本").first.click()
            page.wait_for_selector("button:has-text('恢复')", timeout=10000)
            page.once("dialog", lambda dlg: dlg.accept())
            page.get_by_role("button", name="恢复", exact=True).click()
            page.wait_for_selector("button:has-text('归档'):not(:has-text('归档库'))", timeout=10000)

            # Audit log (server-side pagination + search/outcome filters)
            page.locator("nav.subNav").get_by_role("button", name="审计日志").click()
            page.wait_for_selector("h1:has-text('审计日志')", timeout=10000)
            page.wait_for_selector(".paginationBar", timeout=10000)
            page.get_by_label("结果筛选").select_option("SUCCESS")
            page.wait_for_selector("table tbody tr", timeout=10000)
            page.get_by_label("结果筛选").select_option("")
            page.wait_for_selector(".paginationBar", timeout=10000)
            assert_no_overflow(page, "audit-1440")
            shot(page, "12_review_audit.png")

            # ==================== 8. Mobile 390x844 catalog & login ====================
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
