"""Comprehensive Playwright E2E UI verification covering all PRD F01-F07 flows and responsive viewports."""
import os
import tempfile
import uuid
from pathlib import Path
from playwright.sync_api import sync_playwright
from workflow import BASE, DATA, TOKENS

SHOTS = os.environ.get('DG_SCREENSHOTS')


def main():
    if SHOTS:
        Path(SHOTS).mkdir(parents=True, exist_ok=True)
    with sync_playwright() as p:
        browser = p.chromium.launch(args=['--no-sandbox'])
        ctx = browser.new_context(locale='zh-CN', viewport={'width': 1440, 'height': 900}, accept_downloads=True)
        page = ctx.new_page()
        page.set_default_timeout(8000)

        page_errors = []
        console_errors = []
        page.on('pageerror', lambda exc: page_errors.append(str(exc)))
        page.on('console', lambda msg: console_errors.append(msg.text) if msg.type == 'error' else None)

        def shot(name):
            if SHOTS:
                page.screenshot(path=Path(SHOTS) / f'{name}.png', full_page=False)

        def btn(name):
            return page.get_by_role('button', name=name, exact=True)

        def login(role):
            page.get_by_placeholder('输入访问密钥').fill(TOKENS[role])
            btn('登录').click()
            page.get_by_role('heading', name='数据集目录').wait_for()

        def logout():
            btn('退出登录').click()
            page.get_by_placeholder('输入访问密钥').wait_for()

        def nav_btn(name):
            return page.locator('aside').get_by_role('button', name=name)

        def assert_no_overflow(label):
            info = page.evaluate('''() => {
                const sw = document.documentElement.scrollWidth, iw = window.innerWidth;
                if (sw <= iw) return { ok: true, sw, iw };
                const wide = [...document.querySelectorAll('*')]
                    .filter(el => el.getBoundingClientRect().right > iw + 1)
                    .slice(0, 8)
                    .map(el => el.tagName + '.' + el.className + ':' + Math.round(el.getBoundingClientRect().right));
                return { ok: false, sw, iw, wide };
            }''')
            assert info['ok'], f'Horizontal overflow detected at {label}: {info}'

        # 1. Login: invalid key shows error, then valid editor login
        page.goto(BASE.removesuffix('/api'))
        page.get_by_placeholder('输入访问密钥').fill('wrong-key-value-12345678')
        btn('登录').click()
        page.locator('.error').wait_for()
        shot('01_login_error')
        # Clear expected 401 console error from intentional invalid login test
        console_errors.clear()

        login('editor')
        assert_no_overflow('desktop_catalog')

        # 2. Minimal create (F02) & duplicate slug 409 check
        slug = 'e2e/land-' + uuid.uuid4().hex[:6]
        title = '端到端地表覆盖数据集'
        btn('新建数据集').click()
        dlg = page.get_by_role('dialog')
        dlg.get_by_label('名称').fill(title)
        dlg.get_by_label('唯一标识').fill(slug)
        btn('创建草稿').click()
        page.get_by_text(slug, exact=True).wait_for()

        # Navigate back and test duplicate slug error stays in modal
        nav_btn('数据集目录').click()
        btn('新建数据集').click()
        dlg = page.get_by_role('dialog')
        dlg.get_by_label('名称').fill('重复测试')
        dlg.get_by_label('唯一标识').fill(slug)
        btn('创建草稿').click()
        dlg.locator('.error').wait_for()
        btn('取消').click()
        console_errors.clear()

        # Open created draft -> click submit -> verify jumps to 质量检查 showing Q03 blockers
        page.get_by_text(slug, exact=True).click()
        btn('提交审核').click()
        for expected in ['至少添加一个文件', '填写任务', '填写简介及用途', '填写数据来源', '填写授权条件']:
            page.get_by_text(expected, exact=True).wait_for()
        shot('02_quality_blockers')

        # 3. Upload invalid CSV (422), then valid train.csv, dup.csv (Q04), validation.jsonl (Q05), and bad.png (decode fallback)
        btn('文件与预览').click()
        with tempfile.TemporaryDirectory() as tmp:
            bad_csv = Path(tmp) / 'bad.csv'
            bad_csv.write_text('k,k\n1,2\n', encoding='utf-8')
            bad_png = Path(tmp) / 'bad.png'
            bad_png.write_bytes(b'not-a-valid-png')
            dup_csv = Path(tmp) / 'dup.csv'
            dup_csv.write_bytes((DATA / 'train.csv').read_bytes())

            # Invalid CSV
            btn('上传文件').click()
            page.locator('input[type=file]').set_input_files(bad_csv)
            btn('上传并检查').click()
            page.get_by_role('dialog').locator('.error').wait_for()

            # Retry with valid train.csv clears error and succeeds
            page.locator('input[type=file]').set_input_files(DATA / 'train.csv')
            page.locator('select[name=split]').select_option('train')
            btn('上传并检查').click()
            btn('train.csv').wait_for()
            console_errors.clear()

            # Upload dup.csv with identical bytes in validation split
            btn('上传文件').click()
            page.locator('input[type=file]').set_input_files(dup_csv)
            page.locator('select[name=split]').select_option('validation')
            btn('上传并检查').click()
            btn('dup.csv').wait_for()

            # Verify Q04 duplicate badge in quality tab
            btn('质量检查').click()
            page.get_by_text('移除内容相同的重复文件', exact=True).wait_for()
            assert page.get_by_text('内容重复 · Q04', exact=True).count() == 2
            shot('03_quality_q04_dup')

            # Remove dup.csv
            btn('文件与预览').click()
            dup_row = page.locator('tr', has_text='dup.csv')
            page.once('dialog', lambda d: d.accept())
            dup_row.get_by_role('button', name='从草稿移除').click()
            btn('dup.csv').wait_for(state='detached')

            # Upload validation.jsonl
            btn('上传文件').click()
            page.locator('input[type=file]').set_input_files(DATA / 'validation.jsonl')
            page.locator('select[name=split]').select_option('validation')
            btn('上传并检查').click()
            btn('validation.jsonl').wait_for()

            # Check warning banner & split filter doesn't alter top totals
            page.get_by_text('1 行含空值', exact=False).wait_for()
            page.get_by_label('筛选子集和分片').select_option('default / train')
            assert btn('train.csv').is_visible()
            assert btn('validation.jsonl').count() == 0
            assert page.locator('.stats').inner_text().find('8') != -1
            page.get_by_label('筛选子集和分片').select_option('')

            # Upload corrupted bad.png -> verify preview fallback error + download button
            btn('上传文件').click()
            page.locator('input[type=file]').set_input_files(bad_png)
            page.locator('select[name=split]').select_option('other')
            btn('上传并检查').click()
            btn('bad.png').wait_for()
            btn('bad.png').click()
            dlg = page.get_by_role('dialog')
            dlg.get_by_text('浏览器无法预览该格式，请下载原件查看。', exact=True).wait_for()
            with page.expect_download() as dl:
                dlg.get_by_role('button', name='下载原件').first.click()
            assert dl.value.path().read_bytes() == b'not-a-valid-png'
            shot('04_preview_decode_fallback')
            btn('关闭').click()
            console_errors.clear()

            # Delete bad.png
            bad_row = page.locator('tr', has_text='bad.png')
            page.once('dialog', lambda d: d.accept())
            bad_row.get_by_role('button', name='从草稿移除').click()
            btn('bad.png').wait_for(state='detached')

        # 4. Edit card while on 质量检查 tab -> stays on 质量检查 and shows green check!
        btn('质量检查').click()
        btn('编辑卡片').click()
        dlg = page.get_by_role('dialog')
        dlg.get_by_label('任务').fill('地物分类')
        dlg.get_by_label('简介及用途').fill('端到端验收数据集，含训练与验证分片。')
        dlg.get_by_label('数据来源').fill('本地合成采集')
        dlg.get_by_label('授权条件').fill('仅限内部演示')
        dlg.get_by_label('标签').fill('e2e,遥感')
        btn('保存修改').click()
        page.get_by_text('卡片、文件数量与文件去重检查通过', exact=True).wait_for()

        # Preview train.csv -> pagination footer + download button
        btn('文件与预览').click()
        btn('train.csv').click()
        dlg = page.get_by_role('dialog')
        dlg.get_by_text('草地', exact=True).wait_for()
        dlg.get_by_text('共 5 条', exact=False).wait_for()
        dlg.get_by_text('SHA-256', exact=False).wait_for()
        assert dlg.get_by_role('button', name='下载原件').count() >= 1
        shot('05_preview_csv')
        btn('关闭').click()

        # 5. Submit -> reviewer Reject Modal -> editor revise & resubmit -> reviewer publish
        btn('提交审核').click()
        page.locator('.state.REVIEW').wait_for()
        logout()

        login('reviewer')
        nav_btn('待审核').click()
        page.get_by_text(slug, exact=True).wait_for()
        page.get_by_text(slug, exact=True).click()
        btn('退回').click()
        dlg = page.get_by_role('dialog')
        btn('确认退回').click()
        dlg.get_by_text('请输入退回原因', exact=True).wait_for()
        dlg.locator('textarea').fill('请补充采样范围与使用限制')
        shot('06_reject_modal')
        btn('确认退回').click()
        page.locator('.state.DRAFT').wait_for()
        page.get_by_text('请补充采样范围与使用限制', exact=False).wait_for()
        logout()

        login('editor')
        page.get_by_text(slug, exact=True).click()
        page.get_by_text('请补充采样范围与使用限制', exact=False).wait_for()
        btn('编辑卡片').click()
        page.get_by_role('dialog').get_by_label('简介及用途').fill('已补充采样范围：仅限内部测试，禁止对外传播。')
        btn('保存修改').click()
        page.locator('.state.DRAFT').wait_for()
        btn('提交审核').click()
        page.locator('.state.REVIEW').wait_for()
        logout()

        login('reviewer')
        page.get_by_text(slug, exact=True).click()
        page.once('dialog', lambda d: d.accept())
        btn('通过并发布').click()
        page.locator('.state.PUBLISHED').wait_for()
        logout()

        # 6. Fork v2 & remove train.csv from v2 -> v1 intact -> reader isolation + catalog search/filter/sort
        login('editor')
        page.get_by_text(slug, exact=True).click()
        btn('新建版本').click()
        page.locator('.state.DRAFT').wait_for()
        page.once('dialog', lambda d: d.accept())
        page.locator('tr', has_text='train.csv').get_by_role('button', name='从草稿移除').click()
        btn('train.csv').wait_for(state='detached')
        page.get_by_label('选择版本').select_option('1')
        btn('train.csv').wait_for()
        logout()

        login('reader')
        assert btn('待审核').count() == 0 and btn('归档库').count() == 0 and btn('审计日志').count() == 0
        # Search zero-match & match
        search = page.get_by_label('搜索数据集')
        search.fill('definitely-no-such-dataset-xyz')
        page.get_by_text('未找到匹配项', exact=True).wait_for()
        search.fill(slug)
        page.get_by_text(slug, exact=True).wait_for()
        page.get_by_label('排序').select_option('名称排序')
        page.get_by_label('排序').select_option('行数最多')
        page.get_by_label('排序').select_option('最近更新')
        page.get_by_text(slug, exact=True).click()
        page.get_by_label('选择版本').wait_for()
        opts = page.get_by_label('选择版本').locator('option').all_inner_texts()
        assert len(opts) == 1 and 'v1' in opts[0], opts
        assert btn('上传文件').count() == 0
        with page.expect_download() as dl:
            page.locator('tr', has_text='train.csv').get_by_role('button', name='下载原件').click()
        assert dl.value.path().read_bytes() == (DATA / 'train.csv').read_bytes()
        logout()

        # 7. Archive -> reader blocked -> restore -> audit log check -> reader download matches
        login('reviewer')
        page.get_by_text(slug, exact=True).click()
        page.once('dialog', lambda d: d.accept())
        btn('归档').click()
        page.locator('.state.archived').wait_for()
        page.get_by_text('已归档，恢复后可读取文件。', exact=True).wait_for()
        assert btn('validation.jsonl').is_disabled()
        assert page.locator('tr', has_text='validation.jsonl').get_by_role('button', name='下载原件').is_disabled()
        page.get_by_label('选择版本').select_option('1')
        page.get_by_text('已归档，恢复后可读取文件。', exact=True).wait_for()
        assert btn('train.csv').is_disabled()
        logout()

        login('reader')
        page.get_by_label('搜索数据集').fill(slug)
        page.get_by_text('未找到匹配项', exact=False).wait_for()
        logout()

        login('reviewer')
        nav_btn('归档库').click()
        page.get_by_text(slug, exact=True).click()
        page.once('dialog', lambda d: d.accept())
        btn('恢复').click()
        page.locator('.state.archived').wait_for(state='detached')

        btn('操作记录').click()
        page.get_by_text('创建数据集', exact=True).first.wait_for()
        page.get_by_text('归档', exact=True).first.wait_for()
        page.get_by_text('恢复', exact=True).first.wait_for()
        shot('07_detail_audit')

        # Responsive audit at 390x844
        page.set_viewport_size({'width': 390, 'height': 844})
        assert_no_overflow('mobile_detail_audit')
        btn('质量检查').click()
        assert_no_overflow('mobile_quality')
        shot('08_mobile_quality')
        nav_btn('审计日志').click()
        page.get_by_role('heading', name='审计日志').wait_for()
        assert_no_overflow('mobile_global_audit')
        page.set_viewport_size({'width': 1440, 'height': 900})
        page.get_by_text('退回修改', exact=True).first.wait_for()
        page.get_by_text('审核发布', exact=True).first.wait_for()
        page.get_by_text('派生新版本', exact=True).first.wait_for()
        page.get_by_text('读取原件', exact=True).first.wait_for()
        logout()

        login('reader')
        page.get_by_text(slug, exact=True).click()
        with page.expect_download() as dl:
            page.locator('tr', has_text='train.csv').get_by_role('button', name='下载原件').click()
        assert dl.value.path().read_bytes() == (DATA / 'train.csv').read_bytes()

        assert not page_errors, page_errors
        assert not console_errors, console_errors
        browser.close()
        print('PASS · e2e_ui (F01-F07, Q03-Q06, reject modal, decode fallback, fork isolation, archive/restore, audit, responsive)')


if __name__ == '__main__':
    main()
