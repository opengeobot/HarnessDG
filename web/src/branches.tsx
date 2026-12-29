import { useEffect, useState } from 'react'
import { apiV3 } from './api'
import { Modal } from './shared'

export type BranchInfo = {
  id: number
  dataset_id: number
  name: string
  head_revision_id: number | null
  head_number: number | null
  head_state: string | null
  is_default: boolean
  is_protected: boolean
  is_contrib: boolean
  upstream_status: 'HEALTHY' | 'UPSTREAM_STALE' | 'UPSTREAM_WITHDRAWN'
}

export type TagInfo = {
  id: number
  name: string
  revision_id: number
  revision_number: number
  revision_state: string
  branch_name: string
  note: string
}

export type MrInfo = {
  id: number
  title: string
  description: string
  state: string
  source_branch_id: number
  target_branch_id: number
  source_branch_name: string
  target_branch_name: string
  source_revision_id: number
  source_revision_number: number
  target_is_protected: boolean
  candidate_digest: string
  diff_summary: string | Record<string, number>
  conflict_summary: string | { key: string; kind: string; message: string }[]
  approved_by: number | null
  approved_by_username: string | null
  merged_revision_number: number | null
}

function parseJsonVal<T>(raw: unknown, fallback: T): T {
  if (raw == null) return fallback
  if (typeof raw === 'object') {
    if ('value' in (raw as Record<string, unknown>) && typeof (raw as Record<string, unknown>).value === 'string') {
      try { return JSON.parse(String((raw as Record<string, unknown>).value)) as T } catch { return fallback }
    }
    return raw as T
  }
  if (typeof raw === 'string') {
    try { return JSON.parse(raw) as T } catch { return fallback }
  }
  return fallback
}

export function BranchBar({
  workspaceId,
  datasetId,
  currentRevisionId,
  isEditor,
  onSelectRevision,
}: {
  workspaceId: number
  datasetId: number
  currentRevisionId: number
  isEditor: boolean
  onSelectRevision: (revId: number) => void
}) {
  const [branches, setBranches] = useState<BranchInfo[]>([])
  const [tags, setTags] = useState<TagInfo[]>([])
  const [selectedBranchId, setSelectedBranchId] = useState<number | ''>('')
  const [modal, setModal] = useState<'' | 'branch' | 'tag'>('')
  const [branchName, setBranchName] = useState('')
  const [tagName, setTagName] = useState('')
  const [tagNote, setTagNote] = useState('')
  const [err, setErr] = useState('')

  const base = `/workspaces/${workspaceId}/datasets/${datasetId}`

  async function load() {
    try {
      const [bs, ts] = await Promise.all([
        apiV3<BranchInfo[]>(`${base}/branches`),
        apiV3<TagInfo[]>(`${base}/tags`),
      ])
      setBranches(bs || [])
      setTags(ts || [])
      if (bs?.length && selectedBranchId === '') {
        const def = bs.find((b) => b.is_default) || bs[0]
        setSelectedBranchId(def.id)
      }
    } catch {}
  }

  useEffect(() => {
    load()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [workspaceId, datasetId, currentRevisionId])

  const activeBranch = branches.find((b) => b.id === selectedBranchId) || branches.find((b) => b.is_default)

  return (
    <div className="card" style={{ padding: '10px 14px', marginBottom: 12, display: 'flex', flexWrap: 'wrap', gap: 10, alignItems: 'center', justifyContent: 'space-between' }}>
      <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, alignItems: 'center' }}>
        <span style={{ fontSize: 13, fontWeight: 600 }}>分支：</span>
        <select
          aria-label="选择分支"
          value={selectedBranchId}
          onChange={(e) => {
            const bid = Number(e.target.value)
            setSelectedBranchId(bid)
            const b = branches.find((x) => x.id === bid)
            if (b?.head_revision_id) onSelectRevision(b.head_revision_id)
          }}
        >
          {branches.map((b) => (
            <option key={b.id} value={b.id}>
              {b.is_protected ? '🔒 ' : ''}{b.name}{b.is_default ? ' (默认)' : ''}{b.head_number ? ` · v${b.head_number}` : ''}
            </option>
          ))}
        </select>
        {activeBranch && activeBranch.upstream_status === 'UPSTREAM_STALE' && (
          <span className="pill amber">上游已更新 (UPSTREAM_STALE)</span>
        )}
        {activeBranch && activeBranch.upstream_status === 'UPSTREAM_WITHDRAWN' && (
          <span className="pill rose">上游已撤回 (阻断)</span>
        )}
        {tags.slice(0, 4).map((t) => (
          <button
            key={t.id}
            className="compactBtn"
            title={`不可变标签 ${t.name} → v${t.revision_number} (${t.revision_state})`}
            onClick={() => onSelectRevision(t.revision_id)}
          >
            #{t.name} · v{t.revision_number}
          </button>
        ))}
      </div>
      {isEditor && (
        <div style={{ display: 'flex', gap: 8 }}>
          <button className="compactBtn" onClick={() => { setErr(''); setBranchName(''); setModal('branch') }}>+ 新建分支</button>
          <button className="compactBtn" onClick={() => { setErr(''); setTagName(''); setTagNote(''); setModal('tag') }}>+ 打标签</button>
        </div>
      )}
      {modal === 'branch' && (
        <Modal title="新建数据分支" close={() => setModal('')}>
          <div style={{ display: 'grid', gap: 10 }}>
            <label>分支名<input value={branchName} onChange={(e) => setBranchName(e.target.value)} placeholder="如 exp/clean-v2" /></label>
            {err && <p className="error">{err}</p>}
            <footer style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
              <button onClick={() => setModal('')}>取消</button>
              <button className="primary" onClick={async () => {
                setErr('')
                try {
                  const res = await apiV3<{ id: number; draft_revision_id?: number; head_revision_id?: number }>(
                    `${base}/branches`, 'POST', { name: branchName.trim(), from_revision_id: currentRevisionId, create_draft: true },
                  )
                  setModal('')
                  await load()
                  setSelectedBranchId(res.id)
                  const nextRid = res.draft_revision_id || res.head_revision_id
                  if (nextRid) onSelectRevision(nextRid)
                } catch (e) { setErr((e as Error).message) }
              }}>创建分支</button>
            </footer>
          </div>
        </Modal>
      )}
      {modal === 'tag' && (
        <Modal title="创建不可变标签" close={() => setModal('')}>
          <div style={{ display: 'grid', gap: 10 }}>
            <label>标签名<input value={tagName} onChange={(e) => setTagName(e.target.value)} placeholder="如 release-1.0" /></label>
            <label>备注<input value={tagNote} onChange={(e) => setTagNote(e.target.value)} placeholder="可选说明" /></label>
            {err && <p className="error">{err}</p>}
            <footer style={{ display: 'flex', justifyContent: 'flex-end', gap: 8 }}>
              <button onClick={() => setModal('')}>取消</button>
              <button className="primary" onClick={async () => {
                setErr('')
                try {
                  await apiV3(`${base}/tags`, 'POST', { name: tagName.trim(), revision_id: currentRevisionId, note: tagNote.trim() })
                  setModal('')
                  await load()
                } catch (e) { setErr((e as Error).message) }
              }}>创建标签</button>
            </footer>
          </div>
        </Modal>
      )}
    </div>
  )
}

export function MergeRequestsPanel({
  workspaceId,
  datasetId,
  isEditor,
  isReviewer,
  onMerged,
}: {
  workspaceId: number
  datasetId: number
  isEditor: boolean
  isReviewer: boolean
  onMerged: (newRevId?: number) => void
}) {
  const [branches, setBranches] = useState<BranchInfo[]>([])
  const [mrs, setMrs] = useState<MrInfo[]>([])
  const [srcBid, setSrcBid] = useState<number | ''>('')
  const [tgtBid, setTgtBid] = useState<number | ''>('')
  const [title, setTitle] = useState('')
  const [msg, setMsg] = useState('')
  const [err, setErr] = useState('')

  const base = `/workspaces/${workspaceId}/datasets/${datasetId}`

  async function load() {
    try {
      const [bs, list] = await Promise.all([
        apiV3<BranchInfo[]>(`${base}/branches`),
        apiV3<MrInfo[]>(`${base}/merge-requests`),
      ])
      setBranches(bs || [])
      setMrs(list || [])
      if (bs?.length) {
        const def = bs.find((b) => b.is_default) || bs[0]
        if (tgtBid === '') setTgtBid(def.id)
        const nonDef = bs.find((b) => !b.is_default)
        if (srcBid === '' && nonDef) setSrcBid(nonDef.id)
      }
    } catch (e) { setErr((e as Error).message) }
  }

  useEffect(() => {
    load()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [workspaceId, datasetId])

  return (
    <section className="card pad">
      <h2 style={{ marginBottom: 10 }}>合并请求 (MR · 文件级三方合并)</h2>
      {isEditor && (
        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginBottom: 14, alignItems: 'center' }}>
          <select value={srcBid} onChange={(e) => setSrcBid(Number(e.target.value))}>
            <option value="">选择源分支…</option>
            {branches.map((b) => <option key={b.id} value={b.id}>{b.name}</option>)}
          </select>
          <span>→</span>
          <select value={tgtBid} onChange={(e) => setTgtBid(Number(e.target.value))}>
            <option value="">选择目标分支…</option>
            {branches.map((b) => <option key={b.id} value={b.id}>{b.name}{b.is_protected ? ' (保护)' : ''}</option>)}
          </select>
          <input value={title} onChange={(e) => setTitle(e.target.value)} placeholder="合并标题（可选）" />
          <button
            className="primary"
            disabled={!srcBid || !tgtBid || srcBid === tgtBid}
            onClick={async () => {
              setErr(''); setMsg('')
              try {
                await apiV3(`${base}/merge-requests`, 'POST', { source_branch_id: srcBid, target_branch_id: tgtBid, title: title.trim() })
                setTitle(''); setMsg('已创建合并请求'); await load()
              } catch (e) { setErr((e as Error).message) }
            }}
          >发起 MR</button>
        </div>
      )}
      {err && <p className="error">{err}</p>}
      {msg && <p className="goodLine">{msg}</p>}
      {!mrs.length ? (
        <p className="muted">暂无合并请求记录。</p>
      ) : (
        <div style={{ display: 'grid', gap: 10 }}>
          {mrs.map((mr) => {
            const diff = parseJsonVal<Record<string, number>>(mr.diff_summary, {})
            const conflicts = parseJsonVal<{ key: string; kind: string; message: string }[]>(mr.conflict_summary, [])
            return (
              <div key={mr.id} style={{ border: '1px solid var(--border, #ddd)', borderRadius: 8, padding: 12 }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', flexWrap: 'wrap', gap: 8 }}>
                  <div>
                    <strong>#{mr.id} {mr.title}</strong>{' '}
                    <span className={`pill ${mr.state === 'MERGED' || mr.state === 'READY' ? 'green' : mr.state === 'CONFLICT' || mr.state === 'BLOCKED' ? 'rose' : 'amber'}`}>
                      {mr.state}
                    </span>
                    <div className="muted" style={{ fontSize: 12, marginTop: 4 }}>
                      {mr.source_branch_name} (v{mr.source_revision_number}) → {mr.target_branch_name}
                      {mr.approved_by_username ? ` · 已批准: ${mr.approved_by_username}` : ''}
                      {mr.merged_revision_number ? ` · 合入版本: v${mr.merged_revision_number}` : ''}
                    </div>
                    <div style={{ fontSize: 12, marginTop: 4 }}>
                      新增 {diff.added || 0} · 替换 {diff.replaced || 0} · 删除 {diff.removed || 0} · 冲突 {conflicts.length}
                    </div>
                  </div>
                  {!['MERGED', 'CLOSED'].includes(mr.state) && (
                    <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap', alignItems: 'center' }}>
                      <button className="compactBtn" onClick={async () => {
                        setErr(''); try { await apiV3(`${base}/merge-requests/${mr.id}/refresh`, 'POST'); await load() } catch (e) { setErr((e as Error).message) }
                      }}>刷新预演</button>
                      {isReviewer && mr.state === 'READY' && (
                        <button className="compactBtn" onClick={async () => {
                          setErr(''); try { await apiV3(`${base}/merge-requests/${mr.id}/approve`, 'POST'); setMsg(`已批准 MR #${mr.id}`); await load() } catch (e) { setErr((e as Error).message) }
                        }}>批准</button>
                      )}
                      {(isEditor || isReviewer) && mr.state === 'READY' && (
                        <button className="primary compactBtn" onClick={async () => {
                          setErr(''); try {
                            const res = await apiV3<{ merged_revision_id?: number }>(`${base}/merge-requests/${mr.id}/merge`, 'POST')
                            setMsg(`已合入 MR #${mr.id}`); await load(); onMerged(res.merged_revision_id)
                          } catch (e) { setErr((e as Error).message); await load() }
                        }}>合入</button>
                      )}
                    </div>
                  )}
                </div>
                {conflicts.length > 0 && (
                  <div style={{ marginTop: 8, background: '#fff5f5', padding: 8, borderRadius: 6 }}>
                    {conflicts.map((cf) => (
                      <div key={cf.key} style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8, fontSize: 12, marginBottom: 4 }}>
                        <span><b>{cf.kind}</b> · <code>{cf.key}</code> — {cf.message}</span>
                        {(isEditor || isReviewer) && (
                          <div style={{ display: 'flex', gap: 4 }}>
                            <button className="compactBtn" onClick={async () => {
                              await apiV3(`${base}/merge-requests/${mr.id}/override`, 'POST', { overrides: { [cf.key]: 'source' } }); await load()
                            }}>采用源</button>
                            <button className="compactBtn" onClick={async () => {
                              await apiV3(`${base}/merge-requests/${mr.id}/override`, 'POST', { overrides: { [cf.key]: 'target' } }); await load()
                            }}>保留目标</button>
                          </div>
                        )}
                      </div>
                    ))}
                  </div>
                )}
              </div>
            )
          })}
        </div>
      )}
    </section>
  )
}

export function QualityGatePanel({
  workspaceId,
  datasetId,
  revisionId,
  isReviewer,
}: {
  workspaceId: number
  datasetId: number
  revisionId: number
  isReviewer: boolean
}) {
  const [report, setReport] = useState<Record<string, unknown> | null>(null)
  const [ruleCode, setRuleCode] = useState('ROW_COUNT_DRIFT')
  const [reason, setReason] = useState('')
  const [err, setErr] = useState('')
  const [msg, setMsg] = useState('')

  const base = `/workspaces/${workspaceId}/datasets/${datasetId}/revisions/${revisionId}/quality`

  async function load() {
    try {
      setReport(await apiV3<Record<string, unknown>>(`${base}/report`))
    } catch {}
  }

  useEffect(() => {
    load()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [workspaceId, datasetId, revisionId])

  const blockers = parseJsonVal<{ code: string; scope: string; message: string }[]>(report?.blockers, [])
  const warnings = parseJsonVal<{ code: string; scope: string; message: string; waived?: boolean }[]>(report?.warnings, [])
  const gateStatus = String(report?.gate_status || 'UNKNOWN')

  return (
    <div style={{ marginTop: 18, paddingTop: 14, borderTop: '1px solid var(--border, #e5e7eb)' }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
        <div>
          <strong>V3 分级质量门禁</strong>{' '}
          <span className={`pill ${gateStatus === 'PASSED' || gateStatus === 'WAIVED' ? 'green' : gateStatus === 'BLOCKED' ? 'rose' : 'amber'}`}>
            {gateStatus}
          </span>{' '}
          {report?.overall_score != null && <span className="pill neutral">评分 {String(report.overall_score)}</span>}{' '}
          {Boolean(report?.is_frozen) && <span className="pill neutral">已冻结</span>}
        </div>
        <button className="compactBtn" onClick={async () => {
          setErr(''); try { setReport(await apiV3<Record<string, unknown>>(`${base}/evaluate`, 'POST')); setMsg('已完成重新评估') } catch (e) { setErr((e as Error).message) }
        }}>重新评估</button>
      </div>
      {err && <p className="error">{err}</p>}
      {msg && <p className="goodLine">{msg}</p>}
      {blockers.map((b, i) => (
        <div key={i} className="issueLine"><b>[ERROR 不可豁免]</b> {b.code} ({b.scope}): {b.message}</div>
      ))}
      {warnings.map((w, i) => (
        <div key={i} className="muted" style={{ fontSize: 13, marginBottom: 4 }}>
          <b>[WARNING{w.waived ? ' · 已豁免' : ''}]</b> {w.code} ({w.scope}): {w.message}
        </div>
      ))}
      {isReviewer && warnings.some((w) => !w.waived) && (
        <div style={{ display: 'flex', gap: 8, marginTop: 8, flexWrap: 'wrap' }}>
          <input value={ruleCode} onChange={(e) => setRuleCode(e.target.value)} placeholder="WARNING 规则码" />
          <input value={reason} onChange={(e) => setReason(e.target.value)} placeholder="豁免原因（仅限 WARNING）" style={{ flex: 1, minWidth: 200 }} />
          <button className="compactBtn" onClick={async () => {
            setErr(''); setMsg('')
            try {
              await apiV3(`${base}/waivers`, 'POST', { rule_code: ruleCode.trim(), severity: 'WARNING', reason: reason.trim() })
              setReason(''); setMsg('已创建 WARNING 豁免（代次变更自动失效）'); await load()
            } catch (e) { setErr((e as Error).message) }
          }}>创建 WARNING 豁免</button>
        </div>
      )}
    </div>
  )
}
