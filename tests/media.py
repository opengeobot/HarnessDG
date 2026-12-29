"""Storage and preview smoke tests. Generates small fixtures, requires ffmpeg and Playwright."""
from pathlib import Path
from tempfile import TemporaryDirectory
import os
import subprocess
import uuid
from playwright.sync_api import sync_playwright
from workflow import BASE, TOKENS, call


def fixtures(tmp):
    def create(source, name, *flags):
        subprocess.run(['ffmpeg', '-loglevel', 'error', '-f', 'lavfi', '-i', source, *flags, str(tmp / name)], check=True)
    create('testsrc=size=320x240', 'frame.png', '-frames:v', '1')
    create('anullsrc', 'silence.wav', '-t', '0.5')
    create('color=size=160x90:color=blue', 'clip.webm', '-t', '1', '-c:v', 'libvpx-vp9')
    (tmp / 'notes.txt').write_text('多模态测试数据', encoding='utf-8')
    (tmp / 'extra.bin').write_bytes(b'\x00\xff1234')


with TemporaryDirectory() as directory:
    tmp = Path(directory)
    fixtures(tmp)
    slug = 'sample/media-' + uuid.uuid4().hex[:6]
    meta = dict(slug=slug, title='多模态格式验证集', modality='多模态',
                source='本地生成', task='格式测试', summary='媒体预览与完整性检查', license='内部测试')
    dataset = '/datasets/' + str(call('editor', '/datasets', 'POST', meta)['id'])
    version = '/versions/' + str(call('editor', dataset)['card']['id'])
    for path in tmp.iterdir():
        call('editor', version + '/files', 'POST', path.read_bytes(), filename=path.name)
    detail = call('editor', dataset)
    assert detail['card']['files'] == 5 and detail['card']['rows'] == 0
    for f in detail['files']:
        response = call('editor', version + '/files/' + f['id'] + '/content')
        assert response == (tmp / f['filename']).read_bytes()
    call('editor', version + '/submit', 'POST')
    call('reviewer', version + '/publish', 'POST')
    with sync_playwright() as p:
        browser = p.chromium.launch(args=['--no-sandbox'])
        page = browser.new_page(locale='zh-CN', viewport={'width': 1440, 'height': 900})
        page.set_default_timeout(8000)
        page.goto(BASE.removesuffix('/api'))
        page.get_by_placeholder('输入访问密钥').fill(TOKENS['reader'])
        page.get_by_role('button', name='登录').click()
        page.get_by_text(slug, exact=True).click()
        for name, condition in [
            ('frame.png', 'document.querySelector("img")?.naturalWidth===320'),
            ('silence.wav', 'document.querySelector("audio")?.readyState >= 1'),
            ('clip.webm', 'document.querySelector("video")?.videoWidth===160'),
            ('notes.txt', 'document.querySelector("pre")?.textContent.includes("多模态测试数据")'),
            ('extra.bin', 'document.querySelector("dialog")?.textContent.includes("仅支持下载")')
        ]:
            page.get_by_role('button', name=name).click()
            page.wait_for_function(condition)
            page.get_by_role('button', name='关闭').click()
        browser.close()
    print('PASS · PNG, WAV, WebM, text, binary, original bytes')
