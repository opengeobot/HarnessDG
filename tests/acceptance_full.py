"""Full PRD acceptance suite (A01-A12, error contract, rollback cleanup, tamper recovery, JSONB precision, zero-dup fork)."""
import hashlib
import json
import os
import pathlib
import subprocess
import uuid
from urllib import error, parse, request

BASE = f"http://127.0.0.1:{os.environ.get('DG_PORT', '52023')}/api"
TOKENS = {role: token for _, role, token in (v.split(':') for v in os.environ['DG_KEYS'].split(','))}
DATA = pathlib.Path(__file__).resolve().parent.parent / 'samples'
DG_ROOT = pathlib.Path(os.environ['DG_ROOT']).resolve()
PG_CONTAINER = os.environ.get('DG_PG_CONTAINER', '')


def raw_call(role, path, method='GET', body=None, content_type='application/json', filename=None, expected=200):
    headers = {'Authorization': 'Bearer ' + TOKENS.get(role, 'invalid')}
    data = body
    if filename is not None:
        boundary = uuid.uuid4().hex
        headers['Content-Type'] = 'multipart/form-data; boundary=' + boundary
        data = (
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            f'Content-Type: application/octet-stream\r\n\r\n'
        ).encode() + body + f'\r\n--{boundary}--\r\n'.encode()
    elif isinstance(body, (dict, list)):
        headers['Content-Type'] = 'application/json'
        data = json.dumps(body).encode()
    elif body is not None and content_type:
        headers['Content-Type'] = content_type
    try:
        resp = request.urlopen(request.Request(BASE + path, data, headers, method=method), timeout=40)
    except error.HTTPError as exc:
        resp = exc
    payload = resp.read()
    assert resp.status == expected, (method, path, resp.status, expected, payload[:400])
    ct = resp.headers.get('Content-Type', '')
    return resp.status, payload, ct


def call_json(role, path, method='GET', body=None, filename=None, expected=200):
    _, payload, ct = raw_call(role, path, method, body, filename=filename, expected=expected)
    assert 'json' in ct, (path, ct, payload[:200])
    return json.loads(payload)


def assert_error_message(role, path, method='GET', body=None, content_type='application/json', filename=None, expected=400):
    _, payload, ct = raw_call(role, path, method, body, content_type=content_type, filename=filename, expected=expected)
    assert 'json' in ct, (method, path, expected, ct, payload[:200])
    data = json.loads(payload)
    assert isinstance(data.get('message'), str) and data['message'].strip(), (method, path, data)
    return data['message']


def root_snapshot():
    files = {}
    temps = []
    for p in DG_ROOT.rglob('*'):
        if p.is_file():
            if p.name.startswith('rows-') and p.name.endswith('.tmp'):
                temps.append(str(p))
            else:
                files[str(p.relative_to(DG_ROOT))] = p.stat().st_size
    return files, temps


def psql_scalar(sql):
    proc = subprocess.run(
        ['docker', 'exec', PG_CONTAINER, 'psql', '-U', 'harnessdg', '-d', 'harnessdg', '-tAc', sql],
        capture_output=True, text=True, check=True, timeout=15
    )
    return proc.stdout.strip()


def run_all():
    ed, rv, rd = 'editor', 'reviewer', 'reader'

    # 1. Error contract verification (400 / 401 / 403 / 404 / 409 / 422)
    assert_error_message('invalid', '/me', expected=401)
    assert_error_message(rd, '/datasets', 'POST', {'slug': 'x/y', 'title': 't', 'modality': '表格'}, expected=403)
    assert_error_message(ed, '/datasets', 'POST', b'{bad-json', content_type='application/json', expected=400)
    assert_error_message(ed, '/datasets/not-a-number', expected=400)
    assert_error_message(ed, '/versions/1/files/not-a-uuid/content', expected=400)
    assert_error_message(rv, '/datasets/99999999/archive', 'POST', expected=404)
    assert_error_message(ed, '/datasets', 'POST', {'slug': 'team/a', 'title': '', 'modality': '表格'}, expected=422)
    assert_error_message(ed, '/datasets', 'POST', {'slug': 'team/a', 'title': 'ok', 'modality': '未知'}, expected=422)
    assert_error_message(ed, '/datasets', 'POST', {'slug': 'team/a', 'title': 'a' * 101, 'modality': '表格'}, expected=422)
    assert_error_message(ed, '/datasets', 'POST', {'slug': 'BadSlug', 'title': 'ok', 'modality': '表格'}, expected=422)

    slug = 'accept/full-' + uuid.uuid4().hex[:6]
    card = dict(
        slug=slug, title='完整验收样本', modality='表格', task='地物分类',
        summary='覆盖 A01-A12、回滚清理、篡改恢复和 JSONB 精度。',
        source='合成数据', license='内部验收', tags='验收,精度'
    )
    ds_id = call_json(ed, '/datasets', 'POST', card)['id']
    ds = f'/datasets/{ds_id}'
    assert_error_message(ed, '/datasets', 'POST', card, expected=409)
    assert_error_message(rd, ds, expected=404)
    rev_id = call_json(ed, ds)['card']['id']
    rev = f'/versions/{rev_id}'
    files = f'{rev}/files'

    # Invalid subset / split
    assert_error_message(ed, files + '?subset=bad/sub&split=train', 'POST', b'a\n1\n', filename='s.csv', expected=422)
    assert_error_message(ed, files + '?subset=default&split=unknown', 'POST', b'a\n1\n', filename='s.csv', expected=422)

    sub_enc = parse.quote('区域A', safe='')
    # 2. CSV leading-zero preservation + UTF-8 BOM
    bom_csv = '\ufeffzip,label\n00123,草地\n00456,水体\n'.encode('utf-8')
    raw_call(ed, files + f'?subset={sub_enc}&split=train', 'POST', bom_csv, filename='zip.csv', expected=200)
    detail = call_json(ed, ds)
    zip_asset = detail['files'][0]['id']
    rows_resp = call_json(ed, f'{files}/{zip_asset}/rows?page=1')
    assert rows_resp['rows'][0]['zip'] == '00123', rows_resp

    # 3. Rollback cleanup verification (Q01 dup path, Q02 invalid CSV/JSONL, PG JSONB \u0000)
    before_files, before_temps = root_snapshot()
    assert not before_temps, before_temps
    assert_error_message(ed, files + f'?subset={sub_enc}&split=train', 'POST', bom_csv, filename='zip.csv', expected=409)
    assert_error_message(ed, files + '?split=test', 'POST', b'a,a\n1,2\n', filename='bad_hdr.csv', expected=422)
    assert_error_message(ed, files + '?split=test', 'POST', b'{"a":1}\n{bad}\n', filename='bad.jsonl', expected=422)
    # PG JSONB rejects \u0000 string inside JSONL
    assert_error_message(ed, files + '?split=test', 'POST', b'{"a":"x\\u0000y"}\n', filename='nul.jsonl', expected=422)
    after_files, after_temps = root_snapshot()
    assert before_files == after_files, ('leaked files after failed uploads', set(after_files) - set(before_files))
    assert not after_temps, ('leaked tmp files', after_temps)

    # 4. A12 High-precision decimal preservation in raw HTTP /rows AND PG JSONB
    dec1 = '12345678901234567890.00000000000000000001'
    dec2 = '0.1000000000000000000005'
    prec_jsonl = f'{{"id":1,"d1":{dec1},"d2":{dec2}}}\n'.encode('utf-8')
    raw_call(ed, files + '?subset=precision&split=validation', 'POST', prec_jsonl, filename='dec.jsonl', expected=200)
    detail = call_json(ed, ds)
    dec_asset = next(f['id'] for f in detail['files'] if f['filename'] == 'dec.jsonl')
    _, raw_rows_body, _ = raw_call(ed, f'{files}/{dec_asset}/rows?page=1', expected=200)
    raw_rows_text = raw_rows_body.decode('utf-8')
    assert dec1 in raw_rows_text and dec2 in raw_rows_text, raw_rows_text
    if PG_CONTAINER:
        pg_text = psql_scalar(f"SELECT payload::text FROM data_row WHERE asset_id='{dec_asset}'")
        assert dec1 in pg_text and dec2 in pg_text, pg_text

    # 5. Reject note validation (>500 chars and empty)
    raw_call(ed, rev + '/submit', 'POST', expected=200)
    assert_error_message(rv, rev + '/reject', 'POST', {'note': '   '}, expected=422)
    assert_error_message(rv, rev + '/reject', 'POST', {'note': 'x' * 501}, expected=422)
    raw_call(rv, rev + '/reject', 'POST', {'note': '补充核验说明'}, expected=200)

    # 6. A10 Tamper detection & recovery
    asset_path = DG_ROOT / zip_asset[:2] / zip_asset
    original_bytes = asset_path.read_bytes()
    expected_sha = hashlib.sha256(original_bytes).hexdigest()
    tampered = bytearray(original_bytes)
    tampered[-1] ^= 0xFF
    asset_path.write_bytes(bytes(tampered))
    try:
        assert_error_message(ed, rev + '/submit', 'POST', expected=409)
        assert_error_message(ed, f'{files}/{zip_asset}/content', expected=409)
    finally:
        asset_path.write_bytes(original_bytes)

    # Restore allows submit, publish, and exact download
    raw_call(ed, rev + '/submit', 'POST', expected=200)
    raw_call(rv, rev + '/publish', 'POST', expected=200)
    _, dl_bytes, _ = raw_call(rd, f'{files}/{zip_asset}/content', expected=200)
    assert hashlib.sha256(dl_bytes).hexdigest() == expected_sha

    # 7. Archive / double-archive (409) / restore semantics
    raw_call(rv, ds + '/archive', 'POST', expected=200)
    assert_error_message(rv, ds + '/archive', 'POST', expected=409)
    assert_error_message(rd, ds, expected=404)
    raw_call(rv, ds + '/restore', 'POST', expected=200)
    assert_error_message(rv, ds + '/restore', 'POST', expected=409)

    # 8. Zero duplicate storage on fork (PRD §1.2)
    pre_files, _ = root_snapshot()
    pre_bytes = sum(pre_files.values())
    if PG_CONTAINER:
        pre_assets = int(psql_scalar('SELECT count(*) FROM asset'))
        pre_rows = int(psql_scalar('SELECT count(*) FROM data_row'))
    raw_call(ed, rev + '/fork', 'POST', expected=200)
    post_files, post_temps = root_snapshot()
    post_bytes = sum(post_files.values())
    assert len(post_files) == len(pre_files) and post_bytes == pre_bytes and not post_temps
    if PG_CONTAINER:
        post_assets = int(psql_scalar('SELECT count(*) FROM asset'))
        post_rows = int(psql_scalar('SELECT count(*) FROM data_row'))
        assert post_assets == pre_assets and post_rows == pre_rows

    print('PASS · acceptance_full (error contract, BOM/leading-zero, rollback cleanup, A10 tamper, A12 JSONB precision, zero-dup fork)')


if __name__ == '__main__':
    run_all()
