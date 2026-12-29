"""PRD §8 / A13 capacity, performance, concurrency, and disk-DB reconciliation checks.
Run ONLY against an isolated disposable test instance.
"""
import concurrent.futures
import hashlib
import io
import json
import math
import os
import pathlib
import random
import subprocess
import time
import uuid
from urllib import error, request

BASE = f"http://127.0.0.1:{os.environ.get('DG_PORT', '52023')}/api"
TOKENS = {role: token for _, role, token in (v.split(':') for v in os.environ['DG_KEYS'].split(','))}
DG_ROOT = pathlib.Path(os.environ['DG_ROOT']).resolve()
PG_CONTAINER = os.environ['DG_PG_CONTAINER']


def req(role, path, method='GET', body=None, filename=None, expected=200, timeout=120):
    headers = {'Authorization': 'Bearer ' + TOKENS[role]}
    data = body
    if filename is not None:
        boundary = uuid.uuid4().hex
        headers['Content-Type'] = 'multipart/form-data; boundary=' + boundary
        data = (
            f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
            f'Content-Type: application/octet-stream\r\n\r\n'
        ).encode() + body + f'\r\n--{boundary}--\r\n'.encode()
    elif body is not None:
        headers['Content-Type'] = 'application/json'
        data = json.dumps(body).encode()
    t0 = time.perf_counter()
    try:
        resp = request.urlopen(request.Request(BASE + path, data, headers, method=method), timeout=timeout)
    except error.HTTPError as exc:
        resp = exc
    ttfb = time.perf_counter() - t0
    payload = resp.read()
    elapsed = time.perf_counter() - t0
    assert resp.status in ([expected] if isinstance(expected, int) else expected), (method, path, resp.status, payload[:300])
    return resp.status, payload, ttfb, elapsed


def pct(samples, p):
    s = sorted(samples)
    idx = min(len(s) - 1, max(0, math.ceil(p / 100.0 * len(s)) - 1))
    return s[idx]


def make_50k_csv(tag):
    buf = io.StringIO()
    buf.write('id,category,region,score,note,payload_text\n')
    # ~210 bytes/row -> ~10.5 MiB for 50,000 rows, under 12 MiB structured limit
    filler = 'x' * 145
    for i in range(1, 50001):
        note = '' if i == 10 else ('ok' if i % 2 == 0 else 'good')
        buf.write(f'{i},cat_{i % 20},region_{tag}_{i % 5},0.{i % 9999:04d},{note},{filler}_{i:05d}\n')
    data = buf.getvalue().encode('utf-8')
    assert len(data) <= 12 * 1024 * 1024, len(data)
    return data


def psql(sql):
    proc = subprocess.run(
        ['docker', 'exec', '-i', PG_CONTAINER, 'psql', '-U', 'harnessdg', '-d', 'harnessdg', '-v', 'ON_ERROR_STOP=1', '-tA'],
        input=sql, capture_output=True, text=True, check=True, timeout=120
    )
    return proc.stdout.strip()


def run_all():
    ed, rv, rd = 'editor', 'reviewer', 'reader'

    # 1. Two-way parallel ~10 MiB / 50,000-row CSV structured import
    ds_ids = []
    rev_ids = []
    for tag in ('a', 'b'):
        card = dict(
            slug=f'perf/csv-{tag}-' + uuid.uuid4().hex[:6], title=f'性能CSV-{tag}', modality='表格',
            task='容量测试', summary='50k 行并发导入验收', source='本地合成', license='内部测试', tags='perf'
        )
        _, p, _, _ = req(ed, '/datasets', 'POST', card)
        ds_id = json.loads(p)['id']
        _, dp, _, _ = req(ed, f'/datasets/{ds_id}')
        ds_ids.append(ds_id)
        rev_ids.append(json.loads(dp)['card']['id'])

    csv_a = make_50k_csv('a')
    csv_b = make_50k_csv('b')
    print(f'Generated CSV payloads: {len(csv_a)/1048576:.2f} MiB, {len(csv_b)/1048576:.2f} MiB')

    def upload_one(args):
        rev_id, data, fname = args
        _, _, _, elapsed = req(ed, f'/versions/{rev_id}/files?split=train', 'POST', data, filename=fname, timeout=120)
        return elapsed

    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        import_times = list(pool.map(upload_one, [
            (rev_ids[0], csv_a, 'big_a.csv'),
            (rev_ids[1], csv_b, 'big_b.csv'),
        ]))
    import_p95 = pct(import_times, 95)
    print(f'Structured import (2x 50k rows): times={[round(t, 2) for t in import_times]}s P95={import_p95:.2f}s (target <=20s)')
    assert import_p95 <= 20.0, f'Import P95 too slow: {import_p95:.2f}s'

    _, dp0, _, _ = req(ed, f'/datasets/{ds_ids[0]}')
    d0 = json.loads(dp0)
    assert d0['card']['rows'] == 50000 and d0['card']['missing_rows'] == 1 and d0['card']['duplicate_rows'] == 0
    big_asset = d0['files'][0]['id']

    # Publish dataset A for reader preview tests
    req(ed, f'/versions/{rev_ids[0]}/submit', 'POST')
    req(rv, f'/versions/{rev_ids[0]}/publish', 'POST')

    # 2. Row preview pagination: 50,000 rows, 10 concurrent readers, 500 requests
    rng = random.Random(42)
    pages = [1, 1250, 2500] + [rng.choice([1, 2, 625, 1250, 1875, 2499, 2500, rng.randint(1, 2500)]) for _ in range(497)]

    def fetch_page(pg):
        _, payload, _, elapsed = req(rd, f'/versions/{rev_ids[0]}/files/{big_asset}/rows?page={pg}')
        obj = json.loads(payload)
        assert obj['total'] == 50000 and len(obj['rows']) == 20
        expected_first_id = str((pg - 1) * 20 + 1)
        expected_last_id = str(pg * 20)
        assert obj['rows'][0]['id'] == expected_first_id and obj['rows'][-1]['id'] == expected_last_id
        return elapsed

    # Warmup
    for pg in (1, 1250, 2500):
        fetch_page(pg)

    with concurrent.futures.ThreadPoolExecutor(10) as pool:
        row_times = list(pool.map(fetch_page, pages))
    row_p50, row_p95, row_p99 = pct(row_times, 50), pct(row_times, 95), pct(row_times, 99)
    print(f'Row preview (500 reqs, 10 conc): P50={row_p50*1000:.1f}ms P95={row_p95*1000:.1f}ms P99={row_p99*1000:.1f}ms (target <=500ms)')
    assert row_p95 <= 0.5, f'Row preview P95 too slow: {row_p95*1000:.1f}ms'

    # 3. Multimodal 64 MiB download: 2 concurrent readers
    bin_card = dict(
        slug='perf/bin-' + uuid.uuid4().hex[:6], title='64MiB二进制测试', modality='其他',
        task='大文件下载', summary='64 MiB 并发下载验收', source='本地合成', license='内部测试', tags='perf'
    )
    _, bp, _, _ = req(ed, '/datasets', 'POST', bin_card)
    bin_ds = json.loads(bp)['id']
    _, bdp, _, _ = req(ed, f'/datasets/{bin_ds}')
    bin_rev = json.loads(bdp)['card']['id']
    blob = bytes(range(256)) * (64 * 1024 * 1024 // 256)
    expected_sha = hashlib.sha256(blob).hexdigest()
    req(ed, f'/versions/{bin_rev}/files?split=other', 'POST', blob, filename='blob64.bin', timeout=120)
    _, bdp2, _, _ = req(ed, f'/datasets/{bin_ds}')
    bin_asset = json.loads(bdp2)['files'][0]['id']
    req(ed, f'/versions/{bin_rev}/submit', 'POST')
    req(rv, f'/versions/{bin_rev}/publish', 'POST')

    def download_big(_):
        _, body, ttfb, total = req(rd, f'/versions/{bin_rev}/files/{bin_asset}/content', timeout=120)
        assert len(body) == 64 * 1024 * 1024 and hashlib.sha256(body).hexdigest() == expected_sha
        return ttfb, total

    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        dl_res = list(pool.map(download_big, range(2)))
    print(f'64 MiB download (2 conc): {[(round(t*1000,1), round(e,2)) for t, e in dl_res]} (ttfb_ms, total_s)')

    # 4. Reliability: concurrent submit/publish/fork conflicts
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        sub_codes = list(pool.map(lambda _: req(ed, f'/versions/{rev_ids[1]}/submit', 'POST', expected=[200, 409])[0], range(2)))
    assert sorted(sub_codes) == [200, 409], sub_codes
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        pub_codes = list(pool.map(lambda _: req(rv, f'/versions/{rev_ids[1]}/publish', 'POST', expected=[200, 409])[0], range(2)))
    assert sorted(pub_codes) == [200, 409], pub_codes
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        fork_codes = list(pool.map(lambda _: req(ed, f'/versions/{rev_ids[1]}/fork', 'POST', expected=[200, 409])[0], range(2)))
    assert sorted(fork_codes) == [200, 409], fork_codes

    # 5. Catalog listing: seed 1,000 published datasets x 3 revisions x 10 manifest entries
    asset_cnt = int(psql("SELECT count(*) FROM asset;").splitlines()[-1])
    if asset_cnt < 10:
        for i in range(10 - asset_cnt):
            dummy_id = str(uuid.uuid4())
            p = DG_ROOT / dummy_id[:2] / dummy_id
            p.parent.mkdir(parents=True, exist_ok=True)
            data = f'bench-asset-{i}'.encode()
            p.write_bytes(data)
            sha = hashlib.sha256(data).hexdigest()
            psql(f"INSERT INTO asset(id,sha256,bytes,kind,row_count,missing_rows,duplicate_rows) VALUES ('{dummy_id}','{sha}',{len(data)},'binary',0,0,0);")

    seed_sql = """
    INSERT INTO dataset (slug, owner_name, archived)
    SELECT 'bench/ds-' || lpad(g::text, 4, '0'), 'editor', false
    FROM generate_series(1, 1000) g;

    INSERT INTO revision (dataset_id, number, state, title, modality, task, summary, source, license, tags)
    SELECT d.id, n, 'PUBLISHED', '基准数据集 ' || d.slug, '表格', '分类', '容量基准测试', '合成数据', '内部', 'bench'
    FROM dataset d
    CROSS JOIN generate_series(1, 3) n
    WHERE d.slug LIKE 'bench/ds-%';

    INSERT INTO revision_file (revision_id, asset_id, filename, subset, split)
    SELECT r.id, a.id, 'file_' || s.k || '.bin', 'default', CASE WHEN s.k <= 6 THEN 'train' WHEN s.k <= 8 THEN 'validation' ELSE 'test' END
    FROM revision r
    JOIN dataset d ON d.id = r.dataset_id
    CROSS JOIN generate_series(1, 10) s(k)
    CROSS JOIN LATERAL (
        SELECT id FROM asset ORDER BY id LIMIT 1 OFFSET (s.k - 1)
    ) a
    WHERE d.slug LIKE 'bench/ds-%'
    ON CONFLICT DO NOTHING;
    """
    psql(seed_sql)
    # Verify exact benchmark shape
    rf_count = int(psql("SELECT count(*) FROM revision_file rf JOIN revision r ON r.id=rf.revision_id JOIN dataset d ON d.id=r.dataset_id WHERE d.slug LIKE 'bench/ds-%';").splitlines()[-1])
    assert rf_count == 30000, f'Expected 30000 revision_file rows, got {rf_count}'

    # Warmup catalog
    _, cat_p, _, _ = req(rd, '/datasets')
    cat_items = json.loads(cat_p)
    assert len(cat_items) >= 1000, len(cat_items)
    cat_size = len(cat_p)

    def fetch_catalog(_):
        _, payload, _, elapsed = req(rd, '/datasets')
        assert len(payload) > 10000
        return elapsed

    with concurrent.futures.ThreadPoolExecutor(10) as pool:
        cat_times = list(pool.map(fetch_catalog, range(500)))
    cat_p50, cat_p95, cat_p99 = pct(cat_times, 50), pct(cat_times, 95), pct(cat_times, 99)
    print(f'Catalog ({len(cat_items)} ds, {cat_size/1024:.1f} KiB, 500 reqs, 10 conc): P50={cat_p50*1000:.1f}ms P95={cat_p95*1000:.1f}ms P99={cat_p99*1000:.1f}ms (target <=1000ms)')
    assert cat_p95 <= 1.0, f'Catalog P95 too slow: {cat_p95*1000:.1f}ms'

    # 6. Disk vs DB asset reconciliation
    db_assets = [line for line in psql("SELECT id FROM asset;").splitlines() if line.strip()]
    missing_disk = [aid for aid in db_assets if not (DG_ROOT / aid[:2] / aid).is_file()]
    leftover_tmp = list(DG_ROOT.glob('rows-*.tmp'))
    assert not missing_disk, f'Missing assets on disk: {missing_disk}'
    assert not leftover_tmp, f'Leftover temp files: {leftover_tmp}'
    print(f'PASS · perf_check & reconciliation ({len(db_assets)} assets verified on disk, 0 tmp leftovers)')


if __name__ == '__main__':
    run_all()
