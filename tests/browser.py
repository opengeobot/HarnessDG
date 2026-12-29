"""Optional browser acceptance test. Requires Playwright + Chromium and a disposable instance."""
from playwright.sync_api import sync_playwright
import os
import uuid
from pathlib import Path
from workflow import TOKENS, DATA, BASE

shots = os.environ.get("DG_SCREENSHOTS")
with sync_playwright() as p:
    browser = p.chromium.launch(args=['--no-sandbox'])
    page = browser.new_page(locale="zh-CN", viewport={'width': 1440, 'height': 900})
    page.set_default_timeout(6000)
    errors = []
    page.on("pageerror", lambda exc: errors.append(str(exc)))

    def shot(name):
        if shots:
            page.screenshot(path=Path(shots) / (name + '.png'))

    def button(text):
        return page.get_by_role("button", name=text, exact=True)

    def login(role):
        page.get_by_placeholder('输入访问密钥').fill(TOKENS[role])
        button('登录').click()
        page.get_by_role('heading', name='数据集目录').wait_for()

    page.goto(BASE.removesuffix('/api'))
    page.get_by_placeholder('输入访问密钥').wait_for()
    shot('login')
    login('editor')
    button('新建数据集').click()
    slug = 'vision/labels-' + uuid.uuid4().hex[:6]
    title = '乡村道路场景标注'
    for label, value in [('名称', title), ('唯一标识', slug), ('任务', '地物识别'),
                         ('简介', '训练与验证道路场景分类，按采样批次分组。'), ('来源', '合成样本 01'),
                         ('授权', '仅供内部演示'), ('标签', '交通,道路')]:
        page.get_by_role('dialog').get_by_label(label).fill(value)
    page.get_by_role('dialog').get_by_label('主要模态').select_option('多模态')
    button('创建草稿').click()
    for name, split in [('train.csv', 'train'), ('validation.jsonl', 'validation')]:
        button('上传文件').click()
        page.locator('input[type=file]').set_input_files(DATA / name)
        page.locator('select[name=split]').select_option(split)
        button('上传并检查').click()
        button(name).wait_for()
    button('质量检查').click()
    page.get_by_text("文件内重复记录", exact=False).wait_for()
    shot('quality')
    button('文件与预览').click()
    button('train.csv').click()
    page.get_by_text('草地', exact=True).wait_for()
    shot('preview')
    button('关闭').click()
    button('提交审核').click()
    page.locator('.state.REVIEW').wait_for()
    button('退出登录').click()
    login('reviewer')
    page.get_by_text(slug, exact=True).wait_for()
    shot('catalog')
    page.set_viewport_size({'width': 390, 'height': 844})
    shot('mobile')
    assert page.evaluate('document.documentElement.scrollWidth <= window.innerWidth')
    page.get_by_text(slug, exact=True).click()
    button('通过并发布').wait_for()
    shot('mobile_detail')
    assert page.evaluate('document.documentElement.scrollWidth <= window.innerWidth')
    page.set_viewport_size({'width': 1440, 'height': 900})
    shot('detail')
    page.once('dialog', lambda dialog: dialog.accept())
    button('通过并发布').click()
    page.locator('.state.PUBLISHED').wait_for()
    button('退出登录').click()
    login('reader')
    page.get_by_text(slug, exact=True).click()
    button('train.csv').wait_for()
    assert button('上传文件').count() == 0
    with page.expect_download() as pending:
        button('下载原件').first.click()
    assert pending.value.path().read_bytes() == (DATA / 'train.csv').read_bytes()
    assert not errors, errors
    browser.close()
    print('PASS · browser editor → reviewer → reader, layout, download')
