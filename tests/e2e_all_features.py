"""Exhaustive feature-by-feature Playwright E2E test (T01-T29) against the live HarnessDG web app."""
import hashlib
import json
import os
import re
import subprocess
import tempfile
import uuid
from pathlib import Path
from playwright.sync_api import sync_playwright

PORT = os.environ.get('DG_PORT', '52023')
BASE_URL = f'http://127.0.0.1:{PORT}'
TOKENS = {role: token for _, role, token in (v.split(':') for v in os.environ['DG_KEYS'].split(','))}
SAMPLES = Path(__file__).resolve().parent.parent / 'samples'
SHOTS = os.environ.get('DG_SCREENSHOTS')


def make_media_fixtures(tmp: Path) -> dict[str, Path]:
    def ffmpeg(source, name, *flags):
        subprocess.run(
            ['ffmpeg', '-y', '-loglevel', 'error', '-f', 'lavfi', '-i', source, *flags, str(tmp / name)],
            check=True,
        )

    ffmpeg('testsrc=size=320x240', 'frame.png', '-frames:v', '1')
    ffmpeg('anullsrc', 'silence.wav', '-t', '0.5')
    ffmpeg('color=size=160x90:color=blue', 'clip.webm', '-t', '1', '-c:v', 'libvpx-vp9')

    notes = tmp / 'notes.txt'
    notes.write_text('HarnessDG 多模态中文文本预览验证\n第二行内容。', encoding='utf-8')

    long_md = tmp / 'long_text.md'
    chunk = '# 长文本截断测试\n这是一段用于验证 64 KiB 预览截断提示的中文内容。\n'
    long_text = (chunk * (72000 // len(chunk.encode('utf-8')) + 2)).encode('utf-8')[:72000]
    long_md.write_bytes(long_text)

    extra_bin = tmp / 'extra.bin'
    extra_bin.write_bytes(b'\x00\xff\xfeHARNESSDG-BIN-1234')

    broken_png = tmp / 'broken.png'
    broken_png.write_bytes(b'NOT-A-VALID-PNG-HEADER-DATA')

    return {
        'frame.png': tmp / 'frame.png',
        'silence.wav': tmp / 'silence.wav',
        'clip.webm': tmp / 'clip.webm',
        'notes.txt': notes,
        'long_text.md': long_md,
        'extra.bin': extra_bin,
        'broken.png': broken_png,
    }


def main():
    if SHOTS:
        Path(SHOTS).mkdir(parents=True, exist_ok=True)

    passed = []
    def ok(tid: str, desc: str):
        passed.append(tid)
        print(f'[PASS] {tid} - {desc}', flush=True)

    with sync_playwright() as p:
        mode = 'headed'
        try:
            browser = p.chromium.launch(headless=False, args=['--no-sandbox'])
        except Exception as exc:
            print(f'[INFO] Headed launch unavailable ({type(exc).__name__}), falling back to headless', flush=True)
            mode = 'headless'
            browser = p.chromium.launch(headless=True, args=['--no-sandbox'])
        print(f'[INFO] Browser launched in {mode} mode targeting {BASE_URL}', flush=True)

        ctx = browser.new_context(locale='zh-CN', viewport={'width': 1440, 'height': 900}, accept_downloads=True)
        page = ctx.new_page()
        page.set_default_timeout(10000)

        page_errors: list[str] = []
        console_errors: list[str] = []
        expect_http_error = {'allowed': False}

        page.on('pageerror', lambda exc: page_errors.append(str(exc)))
        def on_console(msg):
            if msg.type == 'error':
                text = msg.text
                if expect_http_error['allowed'] and ('Failed to load resource' in text or '401' in text or '409' in text or '422' in text):
                    return
                console_errors.append(text)
        page.on('console', on_console)

        def shot(name: str):
            if SHOTS:
                page.screenshot(path=Path(SHOTS) / f'{name}.png', full_page=False)

        def btn(name: str, root=None):
            scope = root if root is not None else page
            return scope.get_by_role('button', name=name, exact=True)

        def nav_btn(name: str):
            return page.locator('aside').get_by_role('button', name=name)

        def assert_no_overflow(label: str):
            info = page.evaluate('''() => {
                const sw = document.documentElement.scrollWidth, iw = window.innerWidth;
                if (sw <= iw) return { ok: true, sw, iw };
                const wide = [...document.querySelectorAll('*')]
                    .filter(el => el.getBoundingClientRect().right > iw + 1)
                    .slice(0, 8)
                    .map(el => el.tagName + '.' + el.className + ':' + Math.round(el.getBoundingClientRect().right));
                return { ok: false, sw, iw, wide };
            }''')
            assert info['ok'], f'Horizontal overflow at {label}: {info}'

        def login(role: str):
            page.get_by_placeholder('输入访问密钥').fill(TOKENS[role])
            btn('登录').click()
            page.get_by_role('heading', name='数据集目录').wait_for()

        def logout():
            btn('退出登录').click()
            page.get_by_placeholder('输入访问密钥').wait_for()

        def upload_in_modal(path: Path, subset: str = 'default', split: str = 'train', expect_err: bool = False):
            if expect_err:
                expect_http_error['allowed'] = True
            try:
                page.locator('input[type=file]').set_input_files(path)
                page.locator('input[name=subset]').fill(subset)
                page.locator('select[name=split]').select_option(split)
                with page.expect_response(lambda r: r.request.method == 'POST' and r.url.endswith('/files')) as resp_info:
                    btn('上传并检查').click()
                resp = resp_info.value
                if expect_err:
                    assert resp.status >= 400, f'Expected error status for {path.name} ({subset}/{split}), got {resp.status}'
                    dlg = page.get_by_role('dialog')
                    dlg.locator('.error').wait_for()
                    msg = dlg.locator('.error').inner_text()
                    assert msg.strip(), f'Empty error message for {path.name}'
                    return msg
                assert resp.status == 200, f'Expected 200 for {path.name} ({subset}/{split}), got {resp.status}'
                page.get_by_role('dialog').wait_for(state='detached')
                return ''
            finally:
                expect_http_error['allowed'] = False

        # --- T01: Login page render & invalid key 401 ---
        page.goto(BASE_URL)
        page.get_by_text('HarnessDG').first.wait_for()
        page.get_by_role('heading', name='数据集管理与治理').wait_for()
        page.get_by_role('heading', name='进入工作区').wait_for()
        assert_no_overflow('desktop_login')
        expect_http_error['allowed'] = True
        page.get_by_placeholder('输入访问密钥').fill('invalid-test-key-00000000')
        btn('登录').click()
        err_el = page.locator('.error')
        err_el.wait_for()
        assert '访问密钥无效，请重新输入' in err_el.inner_text()
        assert btn('登录').is_enabled()
        expect_http_error['allowed'] = False
        shot('01_login_error')
        ok('T01', '登录页渲染、无效密钥 401 错误提示与按钮恢复可用')

        # --- T02: Session persistence across reload & clean logout ---
        login('editor')
        assert page.evaluate("Boolean(sessionStorage.getItem('dg'))") is True
        page.reload()
        page.get_by_role('heading', name='数据集目录').wait_for()
        assert page.evaluate("Boolean(sessionStorage.getItem('dg'))") is True
        logout()
        assert page.evaluate("sessionStorage.getItem('dg')") is None
        ok('T02', 'sessionStorage 会话刷新保持与退出清除')

        # --- T03: Role-based sidebar & action visibility ---
        login('editor')
        for label in ('数据集目录', '待审核', '归档库', '审计日志'):
            assert nav_btn(label).count() == 1
        assert btn('新建数据集').count() == 1
        logout()

        login('reviewer')
        for label in ('数据集目录', '待审核', '归档库', '审计日志'):
            assert nav_btn(label).count() == 1
        assert btn('新建数据集').count() == 0
        logout()

        login('reader')
        assert nav_btn('数据集目录').count() == 1
        for label in ('待审核', '归档库', '审计日志'):
            assert nav_btn(label).count() == 0
        assert btn('新建数据集').count() == 0
        assert page.locator('nav.tabs').count() == 0
        logout()
        ok('T03', '三角色侧边栏导航与操作入口权限显隐')

        # --- T09 & T10: Create Dataset validation, minimal draft, duplicate slug 409, same-title coexistence ---
        login('editor')
        tag_hex = uuid.uuid4().hex[:6]
        shared_title = f'全功能验收样本-{tag_hex}'
        slug_a = f'e2e/all-{tag_hex}'
        slug_b = f'e2e/same-{tag_hex}'

        btn('新建数据集').click()
        dlg = page.get_by_role('dialog')
        dlg.get_by_label('数据集名称').fill(shared_title)
        dlg.get_by_label('唯一标识').fill('InvalidSlug')
        expect_http_error['allowed'] = True
        btn('创建草稿').click()
        dlg.locator('.error').wait_for()
        expect_http_error['allowed'] = False
        assert dlg.get_by_label('数据集名称').input_value() == shared_title
        shot('02_create_slug_error')

        dlg.get_by_label('唯一标识').fill(slug_a)
        btn('创建草稿').click()
        page.get_by_text(slug_a, exact=True).wait_for()
        ok('T09', '新建数据集标识格式校验失败保留表单及最小必填项创建草稿')

        # Return via header breadcrumb to test duplicate slug & same-title dataset B
        page.locator('header').get_by_role('button', name='数据集目录').click()
        page.get_by_role('heading', name='数据集目录').wait_for()
        btn('新建数据集').click()
        dlg = page.get_by_role('dialog')
        dlg.get_by_label('数据集名称').fill('重复标识测试')
        dlg.get_by_label('唯一标识').fill(slug_a)
        expect_http_error['allowed'] = True
        btn('创建草稿').click()
        dlg.locator('.error').wait_for()
        expect_http_error['allowed'] = False
        btn('取消').click()

        # Dataset B with exact same display title, different slug & modality
        btn('新建数据集').click()
        dlg = page.get_by_role('dialog')
        dlg.get_by_label('数据集名称').fill(shared_title)
        dlg.get_by_label('唯一标识').fill(slug_b)
        dlg.get_by_label('主要模态').select_option('多模态')
        dlg.get_by_label('标签').fill(f'同名验证,{tag_hex}')
        btn('创建草稿').click()
        page.get_by_text(slug_b, exact=True).wait_for()
        page.locator('header').get_by_role('button', name='数据集目录').click()
        page.get_by_role('heading', name='数据集目录').wait_for()
        # Both datasets share exact same title, distinguished by slug
        page.get_by_label('搜索数据集').fill(shared_title)
        assert page.locator('table.catalog tbody tr').count() == 2
        assert page.get_by_text(slug_a, exact=True).is_visible()
        assert page.get_by_text(slug_b, exact=True).is_visible()
        page.get_by_label('搜索数据集').fill('')
        ok('T10', '重复标识 409 拦截及同名数据集通过唯一标识共存')

        # --- T04: State tabs count & filtering ---
        for tab_label in ('全部', '草稿', '待审核', '已发布'):
            tab_btn = page.locator('nav.tabs button', has_text=tab_label)
            badge = int(tab_btn.locator('span').inner_text())
            tab_btn.click()
            row_count = page.locator('table.catalog tbody tr').count()
            assert row_count == badge, (tab_label, row_count, badge)
            if badge > 0:
                page.get_by_text(f'共 {badge} 个数据集', exact=True).wait_for()
        page.locator('nav.tabs button', has_text='全部').click()
        ok('T04', '目录状态标签页计数与筛选结果一致')

        # --- T06: Modality filter ---
        page.get_by_label('模态').select_option('多模态')
        assert page.get_by_text(slug_b, exact=True).is_visible()
        assert page.get_by_text(slug_a, exact=True).count() == 0
        page.get_by_label('模态').select_option('表格')
        assert page.get_by_text(slug_a, exact=True).is_visible()
        assert page.get_by_text(slug_b, exact=True).count() == 0
        page.get_by_label('模态').select_option('')
        ok('T06', '目录主要模态筛选（表格/多模态/全部）')

        # --- T08: Refresh & Breadcrumb ---
        page.get_by_label('刷新').click()
        page.get_by_text(slug_a, exact=True).wait_for()
        ok('T08', '顶栏刷新按钮与面包屑返回目录')

        # --- Open Dataset A ---
        page.get_by_text(slug_a, exact=True).click()
        page.get_by_role('heading', name=shared_title).wait_for()
        assert_no_overflow('desktop_detail')

        # --- T11: Dataset card placeholders & disabled slug on edit ---
        btn('数据集卡片').click()
        assert page.get_by_text('待填写', exact=True).count() >= 4
        btn('编辑卡片').click()
        dlg = page.get_by_role('dialog')
        assert dlg.get_by_label('唯一标识').is_disabled()
        btn('取消').click()
        ok('T11', '数据集卡片页待填写态与编辑弹窗标识只读')

        # --- T18: Q03 blockers auto-jump ---
        btn('提交审核').click()
        for blocker in ('至少添加一个文件', '填写任务', '填写简介及用途', '填写数据来源', '填写授权条件'):
            page.get_by_text(blocker, exact=True).wait_for()
        for rule in ('Q03 / Q04', 'Q05 / Q06', 'Q07', 'Q08'):
            page.get_by_text(rule, exact=True).wait_for()
        shot('03_q03_blockers')
        ok('T18', 'Q03 缺失元数据及空清单阻断提审并自动定位质量检查页')

        # Prepare temp files for upload & media tests
        with tempfile.TemporaryDirectory() as tmp_str:
            tmp = Path(tmp_str)
            media = make_media_fixtures(tmp)

            # Invalid upload files
            empty_file = tmp / 'empty.csv'
            empty_file.write_bytes(b'')
            dup_hdr_csv = tmp / 'dup_hdr.csv'
            dup_hdr_csv.write_text('k,k\n1,2\n', encoding='utf-8')
            ragged_csv = tmp / 'ragged.csv'
            ragged_csv.write_text('a,b\n1\n', encoding='utf-8')
            bad_jsonl = tmp / 'bad.jsonl'
            bad_jsonl.write_text('{"x":1}\n{"y":2}\n', encoding='utf-8')
            bad_json = tmp / 'bad.json'
            bad_json.write_text('{"a":1}', encoding='utf-8')

            # Valid structured files
            multi_csv = tmp / 'multi_page.csv'
            csv_lines = ['zip,category,score,note']
            for i in range(1, 26):
                csv_lines.append(f'{i + 100:05d},地物{i % 5},0.{90 - (i % 10):02d},样本{i}')
            multi_csv.write_text('\ufeff' + '\n'.join(csv_lines) + '\n', encoding='utf-8')

            dup_copy_csv = tmp / 'dup_copy.csv'
            dup_copy_csv.write_bytes(multi_csv.read_bytes())

            nested_json = tmp / 'nested.json'
            nested_json.write_text(json.dumps([
                {'id': 1, 'meta': {'tags': ['a', 'b'], 'score': 0.95}, 'note': 'ok'},
                {'note': 'ok', 'meta': {'score': 0.95, 'tags': ['a', 'b']}, 'id': 1},
                {'id': 2, 'meta': {'tags': ['c'], 'score': 0.80}, 'note': None},
                {'id': 3, 'meta': {'tags': ['d'], 'score': 0.70}, 'note': '   '},
            ], ensure_ascii=False), encoding='utf-8')

            v2_extra = tmp / 'v2_extra.csv'
            v2_extra.write_text('id,label\n1,新增v2样本\n2,复核样本\n', encoding='utf-8')

            # --- T13: Q01 / Q02 Upload Error Rejection & Recovery ---
            btn('文件与预览').click()
            btn('上传文件').click()
            for bad_path, sub in [
                (empty_file, 'default'),
                (dup_hdr_csv, 'default'),
                (ragged_csv, 'default'),
                (bad_jsonl, 'default'),
                (bad_json, 'default'),
                (multi_csv, 'bad/sub'),
            ]:
                msg = upload_in_modal(bad_path, subset=sub, split='train', expect_err=True)
                assert msg.strip(), f'Expected error for {bad_path.name}'
            # Recover inside the same modal with valid multi_page.csv
            upload_in_modal(multi_csv, subset='default', split='train', expect_err=False)
            btn('multi_page.csv').wait_for()
            ok('T13', 'Q01/Q02 空文件、重复表头、列数不齐、字段漂移、非数组 JSON、非法子集拦截及重试恢复')

            # --- T12: Same-path 409 conflict, nested.json, Chinese subset validation.jsonl ---
            btn('上传文件').click()
            msg409 = upload_in_modal(multi_csv, subset='default', split='train', expect_err=True)
            assert '同名' in msg409 or '重复' in msg409, msg409
            btn('取消').click()

            btn('上传文件').click()
            upload_in_modal(nested_json, subset='default', split='validation')
            btn('nested.json').wait_for()

            btn('上传文件').click()
            upload_in_modal(SAMPLES / 'validation.jsonl', subset='华东批次_01', split='validation')
            btn('validation.jsonl').wait_for()
            ok('T12', 'BOM CSV（25行前导零）、同名冲突 409、嵌套 JSON 数组及中文子集 JSONL 上传')

            # --- T19: Q04 Duplicate SHA-256 highlight & unlink ---
            btn('上传文件').click()
            upload_in_modal(dup_copy_csv, subset='default', split='test')
            btn('dup_copy.csv').wait_for()
            btn('质量检查').click()
            page.get_by_text('移除内容相同的重复文件', exact=True).wait_for()
            assert page.get_by_text('内容重复 · Q04', exact=True).count() == 2
            page.get_by_text('内容重复 · Q04', exact=True).first.scroll_into_view_if_needed()
            shot('04_q04_duplicate_badge')
            btn('文件与预览').click()
            page.once('dialog', lambda d: d.accept())
            page.locator('tr', has_text='dup_copy.csv').get_by_role('button', name='从草稿移除').click()
            btn('dup_copy.csv').wait_for(state='detached')
            btn('质量检查').click()
            assert page.get_by_text('移除内容相同的重复文件', exact=True).count() == 0
            assert page.get_by_text('内容重复 · Q04', exact=True).count() == 0
            ok('T19', 'Q04 跨分片重复字节阻断、双向徽标提示及移除后解除')

            # --- T14: Upload all multimodal assets (row count stays 32!) ---
            btn('文件与预览').click()
            for fname in ('frame.png', 'silence.wav', 'clip.webm', 'notes.txt', 'long_text.md', 'extra.bin', 'broken.png'):
                btn('上传文件').click()
                upload_in_modal(media[fname], subset='media', split='other')
                btn(fname).wait_for()
            stats_text = page.locator('.stats').inner_text()
            assert '10' in stats_text and '32' in stats_text, stats_text
            ok('T14', '多模态全类型原件上传（PNG/WAV/WebM/TXT/长MD/BIN/损坏PNG），结构化行数保持 32 不虚增')

            # --- T15: Subset/Split filter invariant ---
            page.get_by_label('筛选子集和分片').select_option('华东批次_01 / validation')
            assert page.locator('table.filetable tbody tr').count() == 1
            assert btn('validation.jsonl').is_visible()
            assert '10' in page.locator('.stats').inner_text() and '32' in page.locator('.stats').inner_text()
            page.get_by_label('筛选子集和分片').select_option('default / train')
            assert page.locator('table.filetable tbody tr').count() == 1
            assert btn('multi_page.csv').is_visible()
            page.get_by_label('筛选子集和分片').select_option('')
            assert page.locator('table.filetable tbody tr').count() == 10
            ok('T15', '子集/分片筛选准确且不改变顶部版本统计总数')

            # --- T20: Q05 & Q06 warning banner + quality tab + complete card ---
            page.get_by_text('3 行含空值，1 行重复', exact=False).wait_for()
            btn('查看详情').click()
            page.get_by_text('包含空值的记录', exact=False).wait_for()
            page.get_by_text('文件内重复记录', exact=False).wait_for()
            btn('编辑卡片').click()
            dlg = page.get_by_role('dialog')
            task_val = f'多模态地物治理-{tag_hex}'
            summary_val = '全功能端到端验证数据集：涵盖结构化分页、嵌套 JSON、音视频、文本截断、二进制与质量治理。'
            source_val = '本地合成测试批次 2026-12'
            license_val = '仅限内部端到端验收'
            tags_val = f'全功能,验收,{tag_hex}'
            dlg.get_by_label('任务').fill(task_val)
            dlg.get_by_label('简介及用途').fill(summary_val)
            dlg.get_by_label('数据来源').fill(source_val)
            dlg.get_by_label('授权条件').fill(license_val)
            dlg.get_by_label('标签').fill(tags_val)
            btn('保存修改').click()
            # Must stay on 质量检查 tab and show green pass banner!
            page.get_by_text('卡片、文件数量与文件去重检查通过', exact=True).wait_for()
            shot('05_quality_passed')
            ok('T20', 'Q05/Q06 提示横幅跳转质量页、补全卡片后保留标签页并通过静态检查')

            # Check saved metadata verbatim in 数据集卡片 tab
            btn('数据集卡片').click()
            for v in (task_val, summary_val, source_val, license_val, tags_val):
                page.get_by_text(v, exact=True).wait_for()

            # --- T16: Multi-page CSV preview (page 1 <-> page 2) + nested JSON preview ---
            btn('文件与预览').click()
            btn('multi_page.csv').click()
            dlg = page.get_by_role('dialog')
            dlg.get_by_text('00101', exact=True).wait_for()
            dlg.get_by_text('第 1 / 2 页 · 共 25 条', exact=True).wait_for()
            assert dlg.get_by_label('上一页').is_disabled()
            assert dlg.get_by_label('下一页').is_enabled()
            shot('06_preview_csv_p1')
            dlg.get_by_label('下一页').click()
            dlg.get_by_text('00125', exact=True).wait_for()
            dlg.get_by_text('第 2 / 2 页 · 共 25 条', exact=True).wait_for()
            assert dlg.get_by_label('上一页').is_enabled()
            assert dlg.get_by_label('下一页').is_disabled()
            shot('07_preview_csv_p2')
            dlg.get_by_label('上一页').click()
            dlg.get_by_text('00101', exact=True).wait_for()
            assert btn('下载原件', dlg).count() == 1
            btn('关闭').click()

            btn('nested.json').click()
            dlg = page.get_by_role('dialog')
            dlg.get_by_text('"tags"', exact=False).first.wait_for()
            dlg.get_by_text('null', exact=True).wait_for()
            shot('08_preview_nested_json')
            with page.expect_download() as dl:
                btn('下载原件', dlg).click()
            assert dl.value.path().read_bytes() == nested_json.read_bytes()
            btn('关闭').click()
            ok('T16', '结构化多页翻页预览（25行/前导零/页码按钮态）与嵌套 JSON 预览及弹窗下载')

            # --- T17: All media previews, >64KiB truncation, binary, broken image fallback ---
            media_checks = [
                ('frame.png', 'document.querySelector("dialog img")?.naturalWidth === 320'),
                ('silence.wav', 'document.querySelector("dialog audio")?.readyState >= 1'),
                ('clip.webm', 'document.querySelector("dialog video")?.videoWidth === 160'),
                ('notes.txt', 'document.querySelector("dialog pre")?.textContent.includes("多模态中文文本预览验证")'),
                ('long_text.md', 'document.querySelector("dialog pre")?.textContent.length > 1000'),
            ]
            for fname, js_cond in media_checks:
                btn(fname).click()
                dlg = page.get_by_role('dialog')
                page.wait_for_function(js_cond)
                if fname == 'notes.txt':
                    dlg.get_by_text('纯文本预览（完整内容）', exact=True).wait_for()
                if fname == 'long_text.md':
                    dlg.get_by_text('仅显示前 64 KiB，完整内容请下载原件', exact=True).wait_for()
                    pre_bytes = dlg.locator('pre').evaluate('el => new TextEncoder().encode(el.textContent).length')
                    assert pre_bytes <= 65536, pre_bytes
                if fname == 'frame.png':
                    shot('09_preview_image')
                assert btn('下载原件', dlg).count() == 1
                btn('关闭').click()

            # Binary file: single download button + exact bytes
            btn('extra.bin').click()
            dlg = page.get_by_role('dialog')
            dlg.get_by_text('该格式仅支持下载原件。', exact=True).wait_for()
            assert btn('下载原件', dlg).count() == 1
            with page.expect_download() as dl:
                btn('下载原件', dlg).click()
            assert dl.value.path().read_bytes() == media['extra.bin'].read_bytes()
            btn('关闭').click()

            # Broken PNG: decode fallback error + single download button + exact bytes
            expect_http_error['allowed'] = True
            btn('broken.png').click()
            dlg = page.get_by_role('dialog')
            dlg.get_by_text('浏览器无法预览该格式，请下载原件查看。', exact=True).wait_for()
            assert btn('下载原件', dlg).count() == 1
            with page.expect_download() as dl:
                btn('下载原件', dlg).click()
            assert dl.value.path().read_bytes() == media['broken.png'].read_bytes()
            shot('10_preview_broken_fallback')
            btn('关闭').click()
            expect_http_error['allowed'] = False

            # Remove broken.png before submitting
            page.once('dialog', lambda d: d.accept())
            page.locator('tr', has_text='broken.png').get_by_role('button', name='从草稿移除').click()
            btn('broken.png').wait_for(state='detached')
            ok('T17', '全模态预览（PNG/WAV/WebM/TXT完整/MD>64KiB截断/BIN下载/损坏PNG降级兜底且单下载按钮）')

            # --- T05 & T07: 5-dimension keyword search & 3 sort modes on Catalog ---
            page.locator('header').get_by_role('button', name='数据集目录').click()
            page.get_by_role('heading', name='数据集目录').wait_for()
            search = page.get_by_label('搜索数据集')
            for q in (shared_title, slug_a, task_val, 'editor', tags_val.split(',')[0]):
                search.fill(q)
                assert page.get_by_text(slug_a, exact=True).is_visible(), f'Search failed for: {q}'
            search.fill('__no_match_keyword_99999__')
            page.get_by_text('未找到匹配项', exact=True).wait_for()
            page.get_by_text('试试其他关键词或筛选条件。', exact=False).wait_for()
            search.fill('')
            ok('T05', '五维关键词检索（名称/标识/任务/负责人/标签）与无结果引导')

            # Sort checks
            page.get_by_label('排序').select_option('行数最多')
            row_texts = page.locator('table.catalog tbody tr').all_inner_texts()
            nums = []
            for txt in row_texts:
                m = re.search(r'([\d,]+)\s*行', txt)
                assert m, txt
                nums.append(int(m.group(1).replace(',', '')))
            assert nums == sorted(nums, reverse=True), nums
            assert slug_a in row_texts[0], row_texts[0]

            page.get_by_label('排序').select_option('名称排序')
            titles_sorted = page.locator('table.catalog tbody tr td:first-child b').all_inner_texts()
            assert len(titles_sorted) >= 2
            page.get_by_label('排序').select_option('最近更新')
            ok('T07', '三种排序方式（行数最多降序实测、名称排序、最近更新）')

            # --- T21: Submit for review & lock edit actions ---
            page.get_by_text(slug_a, exact=True).click()
            btn('提交审核').click()
            page.locator('.state.REVIEW').wait_for()
            assert btn('编辑卡片').count() == 0
            assert btn('上传文件').count() == 0
            assert page.get_by_role('button', name='从草稿移除').count() == 0
            logout()

            login('reviewer')
            review_badge = int(nav_btn('待审核').locator('span').inner_text())
            assert review_badge >= 1
            nav_btn('待审核').click()
            page.get_by_role('heading', name='待审核').wait_for()
            assert_no_overflow('desktop_review_queue')
            page.get_by_text(slug_a, exact=True).wait_for()
            ok('T21', '提交审核后状态锁定及审核员待审核队列徽标/列表联动')

            # --- T22: Reject modal validation, counter, revise & resubmit ---
            page.get_by_text(slug_a, exact=True).click()
            btn('退回').click()
            dlg = page.get_by_role('dialog')
            btn('确认退回').click()
            dlg.get_by_text('请输入退回原因', exact=True).wait_for()
            reason = '请补充采集批次与授权范围说明'
            dlg.locator('textarea').fill(reason)
            dlg.get_by_text(f'{len(reason)} / 500', exact=True).wait_for()
            shot('11_reject_modal')
            btn('确认退回').click()
            page.locator('.state.DRAFT').wait_for()
            page.get_by_text(reason, exact=False).wait_for()
            logout()

            login('editor')
            page.get_by_text(slug_a, exact=True).click()
            page.get_by_text(reason, exact=False).wait_for()
            btn('编辑卡片').click()
            page.get_by_role('dialog').get_by_label('简介及用途').fill(summary_val + ' 已补充采集批次与内部授权声明。')
            btn('保存修改').click()
            btn('提交审核').click()
            page.locator('.state.REVIEW').wait_for()
            logout()
            ok('T22', '审核退回弹窗必填校验、字符计数、退回原因回显、修订重提')

            # --- T23: Publish confirm dismiss vs accept ---
            login('reviewer')
            nav_btn('待审核').click()
            page.get_by_text(slug_a, exact=True).click()
            page.once('dialog', lambda d: d.dismiss())
            btn('通过并发布').click()
            assert page.locator('.state.REVIEW').is_visible()
            page.once('dialog', lambda d: d.accept())
            btn('通过并发布').click()
            page.locator('.state.PUBLISHED').wait_for()
            logout()
            ok('T23', '发布二次确认（取消保持待审核、确认正式发布 v1）')

            # --- T24: Reader sees v1 only, draft dataset B hidden, download filename & bytes match ---
            login('reader')
            assert page.get_by_text(slug_a, exact=True).is_visible()
            assert page.get_by_text(slug_b, exact=True).count() == 0
            page.get_by_text(slug_a, exact=True).click()
            page.get_by_label('选择版本').wait_for()
            with page.expect_download() as dl:
                page.locator('tr', has_text='multi_page.csv').get_by_role('button', name='下载原件').click()
            assert dl.value.suggested_filename == 'multi_page.csv'
            v1_sha = hashlib.sha256(dl.value.path().read_bytes()).hexdigest()
            assert v1_sha == hashlib.sha256(multi_csv.read_bytes()).hexdigest()
            logout()
            ok('T24', '读者隔离（草稿不可见）及 v1 下载原文件名与 SHA-256 逐字节一致')

            # --- T25: Fork v2, mutate v2, verify reader isolated on v1, publish v2, reader switches v2<->v1 ---
            login('editor')
            page.get_by_text(slug_a, exact=True).click()
            btn('新建版本').click()
            page.locator('.state.DRAFT').wait_for()
            assert 'v2' in page.get_by_label('选择版本').locator('option:checked').inner_text()
            page.once('dialog', lambda d: d.accept())
            page.locator('tr', has_text='multi_page.csv').get_by_role('button', name='从草稿移除').click()
            btn('multi_page.csv').wait_for(state='detached')
            btn('上传文件').click()
            upload_in_modal(v2_extra, subset='v2_batch', split='train')
            btn('v2_extra.csv').wait_for()
            # Editor checks v1 still intact & read-only
            page.get_by_label('选择版本').select_option('1')
            btn('multi_page.csv').wait_for()
            assert btn('上传文件').count() == 0
            page.get_by_label('选择版本').select_option('2')
            btn('v2_extra.csv').wait_for()
            logout()

            # Reader still sees ONLY v1
            login('reader')
            page.get_by_text(slug_a, exact=True).click()
            page.get_by_label('选择版本').wait_for()
            opts = page.get_by_label('选择版本').locator('option').all_inner_texts()
            assert len(opts) == 1 and 'v1' in opts[0], opts
            with page.expect_download() as dl:
                page.locator('tr', has_text='multi_page.csv').get_by_role('button', name='下载原件').click()
            assert hashlib.sha256(dl.value.path().read_bytes()).hexdigest() == v1_sha
            logout()

            # Editor submits v2, reviewer publishes v2
            login('editor')
            page.get_by_text(slug_a, exact=True).click()
            btn('提交审核').click()
            page.locator('.state.REVIEW').wait_for()
            logout()

            login('reviewer')
            nav_btn('待审核').click()
            page.get_by_text(slug_a, exact=True).click()
            page.once('dialog', lambda d: d.accept())
            btn('通过并发布').click()
            page.locator('.state.PUBLISHED').wait_for()
            logout()

            # Reader defaults to v2, can switch back to v1 and download identical bytes
            login('reader')
            page.get_by_text(slug_a, exact=True).click()
            page.get_by_label('选择版本').wait_for()
            assert page.get_by_label('选择版本').input_value() == '2'
            btn('v2_extra.csv').wait_for()
            page.get_by_label('选择版本').select_option('1')
            btn('multi_page.csv').wait_for()
            with page.expect_download() as dl:
                page.locator('tr', has_text='multi_page.csv').get_by_role('button', name='下载原件').click()
            assert hashlib.sha256(dl.value.path().read_bytes()).hexdigest() == v1_sha
            logout()
            ok('T25', '派生 v2 增删文件隔离、v2 发布前读者锁定 v1、发布后默认 v2 且可回切下载一致 v1')

            # --- T26 & T27: Archive -> reader blocked -> restore -> reader download matches ---
            login('reviewer')
            page.get_by_text(slug_a, exact=True).click()
            page.once('dialog', lambda d: d.accept())
            btn('归档').click()
            page.locator('.state.archived').wait_for()
            page.get_by_text('已归档，恢复后可读取文件。', exact=True).wait_for()
            assert btn('v2_extra.csv').is_disabled()
            assert page.locator('tr', has_text='v2_extra.csv').get_by_role('button', name='下载原件').is_disabled()
            nav_btn('归档库').click()
            page.get_by_role('heading', name='归档库').wait_for()
            assert_no_overflow('desktop_archive')
            page.get_by_text(slug_a, exact=True).wait_for()
            shot('12_archive_list')
            logout()

            login('reader')
            page.get_by_label('搜索数据集').fill(slug_a)
            page.get_by_text('未找到匹配项', exact=True).wait_for()
            logout()
            ok('T26', '归档阻断预览/下载、归档库独立展示及读者彻底不可见')

            login('reviewer')
            nav_btn('归档库').click()
            page.get_by_text(slug_a, exact=True).click()
            page.once('dialog', lambda d: d.accept())
            btn('恢复').click()
            page.locator('.state.archived').wait_for(state='detached')
            logout()

            login('reader')
            page.get_by_text(slug_a, exact=True).click()
            page.get_by_label('选择版本').select_option('1')
            with page.expect_download() as dl:
                page.locator('tr', has_text='multi_page.csv').get_by_role('button', name='下载原件').click()
            assert hashlib.sha256(dl.value.path().read_bytes()).hexdigest() == v1_sha
            logout()
            ok('T27', '归档恢复后原有版本可见性与 v1 字节一致性完整恢复')

            # --- T28: Audit logs (detail + global) contain all 12 actions ---
            login('reviewer')
            page.get_by_text(slug_a, exact=True).click()
            btn('操作记录').click()
            required_actions = [
                '创建数据集', '编辑卡片', '上传文件', '移除文件',
                '提交审核', '退回修改', '审核发布', '派生新版本',
                '归档', '恢复', '预览记录', '读取原件',
            ]
            page.locator('table tbody tr').first.wait_for()
            detail_audit_text = page.locator('section.surface table').inner_text()
            for act in required_actions:
                assert act in detail_audit_text, f'Missing action in dataset audit: {act}'
            shot('13_detail_audit_all_12')

            nav_btn('审计日志').click()
            page.get_by_role('heading', name='审计日志').wait_for()
            page.locator('table tbody tr').first.wait_for()
            page.get_by_label('刷新').click()
            page.locator('table tbody tr').first.wait_for()
            global_audit_text = page.locator('section.surface table').inner_text()
            for act in required_actions:
                assert act in global_audit_text, f'Missing action in global audit: {act}'
            shot('14_global_audit')
            ok('T28', '数据集内操作记录与全局审计日志完整包含全部 12 类动作并支持刷新')

            # --- T29: Full desktop & mobile responsive overflow audit + zero runtime errors ---
            assert_no_overflow('desktop_global_audit')
            page.set_viewport_size({'width': 390, 'height': 844})
            assert_no_overflow('mobile_global_audit')
            nav_btn('数据集目录').click()
            page.get_by_role('heading', name='数据集目录').wait_for()
            assert_no_overflow('mobile_catalog')
            shot('15_mobile_catalog')
            page.get_by_text(slug_a, exact=True).click()
            page.get_by_label('选择版本').wait_for()
            assert_no_overflow('mobile_detail_files')
            btn('数据集卡片').click()
            assert_no_overflow('mobile_detail_card')
            btn('质量检查').click()
            assert_no_overflow('mobile_detail_quality')
            shot('16_mobile_quality')
            btn('操作记录').click()
            assert_no_overflow('mobile_detail_audit')
            btn('文件与预览').click()
            btn('v2_extra.csv').click()
            page.get_by_role('dialog').get_by_text('新增v2样本', exact=True).wait_for()
            assert_no_overflow('mobile_preview_modal')
            btn('关闭').click()
            assert not page_errors, f'Page errors: {page_errors}'
            assert not console_errors, f'Console errors: {console_errors}'
            ok('T29', '桌面 1440px 与窄屏 390px 全视图零横向溢出、零 pageerror、零意外 console error')

        browser.close()
    print(f'\nALL {len(passed)}/29 AUTOMATED E2E CHECKS PASSED ({mode} mode)!')


if __name__ == '__main__':
    main()
