"""End-to-end HTTP checks against a disposable instance with all three roles."""
import concurrent.futures
import json
import os
import pathlib
import uuid
from urllib import error, request

BASE = f"http://127.0.0.1:{os.environ.get('DG_PORT', '52023')}/api"
TOKENS = {role: token for _, role, token in (v.split(':') for v in os.environ['DG_KEYS'].split(','))}
DATA = pathlib.Path(__file__).resolve().parent.parent / 'samples'


def call(role, path, method="GET", data=None, expected=200, filename=None):
    headers = {"Authorization": "Bearer " + TOKENS.get(role, "invalid")}
    if filename:
        boundary = uuid.uuid4().hex
        headers['Content-Type'] = 'multipart/form-data; boundary=' + boundary
        data = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
                f'Content-Type: application/octet-stream\r\n\r\n').encode() + data + f'\r\n--{boundary}--\r\n'.encode()
    elif data is not None:
        headers['Content-Type'] = 'application/json'
        data = json.dumps(data).encode()
    try:
        response = request.urlopen(request.Request(BASE + path, data, headers, method=method), timeout=40)
    except error.HTTPError as failure:
        response = failure
    body = response.read()
    assert response.status in ([expected] if isinstance(expected, int) else expected), (method, path, response.status, body[:500])
    if isinstance(expected, list):
        return response.status
    return json.loads(body) if body and "json" in response.headers.get("Content-Type", "") else body


def workflow():
    editor, reviewer, reader = 'editor', 'reviewer', 'reader'
    card = dict(slug='atlas/land-' + uuid.uuid4().hex[:6], title='地表覆盖分类样本', modality='表格',
                task='地物分类', summary='用于验证地表分类与标注质量。', source='团队合成示例',
                license='仅限内部演示', tags='遥感,土地覆盖')
    call('invalid', '/datasets', expected=401)
    call(reader, '/datasets', 'POST', card, 403)
    ds = '/datasets/' + str(call(editor, '/datasets', 'POST', card)['id'])
    call(editor, '/datasets', 'POST', card, 409)
    rev = '/versions/' + str(call(editor, ds)['card']['id'])
    call(reader, ds, expected=404)
    call(editor, rev + '/submit', 'POST', expected=422)
    files = rev + '/files'
    for name, data in [('a.csv', b'k,k\n1,2'), ('b.csv', b'a,b\n1'), ('c.jsonl', b'{"x":1}\n{"y":2}'),
                       ('d.json', b'[]'), ('e.txt', b''), ('../file.csv', b'a\nx')]:
        call(editor, files, 'POST', data, 422, name)
    assert not call(editor, ds)['files']
    train = (DATA / 'train.csv').read_bytes()
    call(editor, files + '?split=train', 'POST', train, filename='train.csv')
    call(editor, files + '?split=train', 'POST', train, 409, 'train.csv')
    call(editor, files + '?split=validation', 'POST', train, filename='copy.csv')
    call(editor, rev + '/submit', 'POST', expected=422)
    copy = next(f for f in call(editor, ds)['files'] if f['filename'] == 'copy.csv')
    call(editor, files + '/' + copy['id'], 'DELETE')
    call(editor, files + '?split=validation', 'POST', (DATA / 'validation.jsonl').read_bytes(), filename='验证.jsonl')
    detail = call(editor, ds)
    assert detail['card']['rows'] == 8 and detail['card']['missing_rows'] == 1
    original = files + '/' + detail['files'][0]['id']
    call(reader, original + '/rows', expected=404)
    call(reader, original + '/content', expected=404)
    assert call(editor, original + '/rows')['rows'][0]['category'] == '草地'
    call(editor, rev + '/submit', 'POST')
    call(editor, rev + '/publish', 'POST', expected=403)
    call(editor, rev, 'PUT', card, 409)
    call(reviewer, rev + '/reject', 'POST', expected=422)
    call(reviewer, rev + '/reject', 'POST', {"note": "请补充用途"})
    assert call(editor, ds)['card']['note'] == '请补充用途'
    call(editor, rev, 'PUT', dict(card, summary='用于内部演示标注质量，禁止用于训练。'))
    call(editor, rev + '/submit', 'POST')
    call(reviewer, rev + '/publish', 'POST')
    assert call(reader, original + '/content') == train
    call(editor, original, 'DELETE', expected=409)
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        codes = list(pool.map(lambda _: call(editor, rev + '/fork', 'POST', expected=[200,409]), range(2)))
    assert sorted(codes) == [200,409]
    v2 = call(editor, ds)
    assert v2['card']['number'] == 2
    assert call(reader, ds)['card']['number'] == 1
    assert any(c['slug'] == card['slug'] and c['number'] == 1 for c in call(reader, '/datasets'))
    call(reader, ds + '?version=2', expected=404)
    second = '/versions/' + str(v2['card']['id']) + '/files'
    call(editor, second + '/' + detail['files'][0]['id'], 'DELETE')
    assert call(reader, original + '/content') == train
    call(editor, second, 'POST', b'[{"id":1},{"id":1}]', filename='extra.json')
    assert call(editor, ds)['card']['duplicate_rows'] == 1
    call(reviewer, ds + '/archive', 'POST')
    call(reader, ds, expected=404)
    call(reader, original + '/content', expected=404)
    call(editor, original + '/rows', expected=404)
    call(editor, second, 'POST', train, 409, 'more.csv')
    call(reviewer, ds + '/restore', 'POST')
    assert call(reader, original + '/content') == train
    call(reader, '/events', expected=403)
    actions = {e['action'] for e in call(reviewer, '/events?dataset=' + ds.split('/')[-1])}
    assert {'create', 'edit', 'upload', 'unlink', 'submit', 'reject', 'publish', 'fork', 'archive',
            'restore', 'preview', 'access'} <= actions
    print('PASS · import, validation, permissions, review, concurrent fork, snapshot, archive and audit')


if __name__ == '__main__':
    workflow()
