import { FormEvent, useEffect, useState } from 'react'
import {
  Archive,
  ArchiveRestore,
  Check,
  ChevronLeft,
  ChevronRight,
  CircleAlert,
  Download,
  FilePlus2,
  FileText,
  GitFork,
  Pencil,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  Trash2,
  Undo2,
  UploadCloud,
} from 'lucide-react'
import {
  AiQueryResponse,
  api,
  apiRangeBytes,
  Asset,
  Card,
  date,
  datasetKindLabels,
  DictOption,
  DictOptionsMap,
  DiffResult,
  RevisionDetail,
  size,
  states,
  Workspace,
} from './api'
import { buildModelScopeTemplate, CopyButton, DatasetIntroView } from './datasetIntro'
import { ChunkUploader } from './chunkUploader'
import { BranchBar, MergeRequestsPanel, QualityGatePanel } from './branches'
import { HistoryTable, Mark, Modal, modalityIcons, Pagination, StateBadge, useClientPagination } from './shared'

let pendingEditReadmeDatasetId: number | null = null
let pendingAiGenerateDatasetId: number | null = null

function PreviewModal({
  workspaceId,
  datasetId,
  revId,
  file,
  close,
  onDownload,
}: {
  workspaceId: number
  datasetId: number
  revId: number
  file: Asset
  close: () => void
  onDownload: (f: Asset) => void
}) {
  const [page, setPage] = useState(1)
  const [table, setTable] = useState<{ total: number; rows: Record<string, unknown>[] }>()
  const [media, setMedia] = useState('')
  const [error, setError] = useState('')
  const basePath = `/workspaces/${workspaceId}/datasets/${datasetId}/revisions/${revId}/files/${file.id}`

  useEffect(() => {
    let active = true
    let url = ''
    setError('')
    async function load() {
      if (file.row_count > 0) {
        setTable(undefined)
        const res = await api<{ total: number; rows: Record<string, unknown>[] }>(`${basePath}/rows?page=${page}`)
        if (active) setTable(res)
      } else if (file.kind === 'text') {
        // True HTTP Range request: fetch only first 64 KiB instead of buffering entire file as a Blob
        const range = await apiRangeBytes(`${basePath}/content`, 0, 65535)
        if (!active) return
        const bytes = range.bytes
        let end = bytes.length
        if (range.total > bytes.length && end > 0) {
          let i = end - 1
          while (i >= 0 && (bytes[i] & 0xc0) === 0x80) i--
          if (i >= 0) {
            const b = bytes[i]
            const need = (b & 0xe0) === 0xc0 ? 2 : (b & 0xf0) === 0xe0 ? 3 : (b & 0xf8) === 0xf0 ? 4 : 1
            if (end - i < need) end = i
          }
        }
        let decoded = ''
        try {
          decoded = new TextDecoder('utf-8', { fatal: true }).decode(bytes.subarray(0, end))
        } catch {
          decoded = new TextDecoder('gb18030').decode(bytes.subarray(0, end))
        }
        if (active) setMedia(decoded.replace(/^\uFEFF/, ''))
      } else if (file.kind === 'audio' || file.kind === 'video') {
        // Stream via native browser Range 206 requests instead of downloading entire file into JS RAM
        if (active) setMedia(`/api/v2${basePath}/content`)
      } else if (file.kind === 'image') {
        const blob = await api<Blob>(`${basePath}/content`, 'GET', undefined, { raw: true })
        if (!active) return
        const ext = file.path.split('.').pop()?.toLowerCase() || ''
        const mime = 'image/' + (ext === 'jpg' ? 'jpeg' : ext)
        url = URL.createObjectURL(blob.slice(0, blob.size, mime))
        setMedia(url)
      }
    }
    load().catch((e) => active && setError(e.message))
    return () => {
      active = false
      if (url) URL.revokeObjectURL(url)
    }
  }, [basePath, file.kind, file.path, file.row_count, page])

  const fields = Array.from(
    new Set((table?.rows || []).flatMap((r) => Object.keys(r || {}))),
  )
  const fail = () => setError('浏览器无法预览该格式，请下载原件查看。')

  return (
    <Modal title={file.path} close={close} wide>
      <div className="muted" style={{ marginBottom: 14 }}>
        {file.subset} / {file.split} · {size(file.bytes)} · {file.row_count ? `${file.row_count} 行` : file.kind}
        {file.metadata && Boolean(file.metadata.width) && ` · ${file.metadata.width}×${file.metadata.height}`}
        {file.metadata && Boolean(file.metadata.duration_sec) && ` · ${file.metadata.duration_sec}s`}
      </div>
      {error ? (
        <div className="previewFallback">
          <p className="error">{error}</p>
          <button className="primary" onClick={() => onDownload(file)}>
            <Download size={16} /> 下载原件
          </button>
        </div>
      ) : file.row_count > 0 ? (
        table ? (
          <>
            <div className="scroll">
              <table className="preview">
                <thead>
                  <tr>
                    <th>#</th>
                    {fields.map((k) => (
                      <th key={k}>{k}</th>
                    ))}
                  </tr>
                </thead>
                <tbody>
                  {table.rows.map((row, idx) => (
                    <tr key={idx}>
                      <td>{(page - 1) * 20 + idx + 1}</td>
                      {fields.map((k) => (
                        <td key={k}>{typeof row[k] === 'string' ? String(row[k]) : JSON.stringify(row[k])}</td>
                      ))}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <div className="pagerBar">
              <small>
                第 {page} / {Math.ceil(table.total / 20)} 页 · 共 {table.total.toLocaleString()} 条
              </small>
              <button aria-label="上一页" disabled={page === 1} onClick={() => setPage(page - 1)}>
                <ChevronLeft size={16} />
              </button>
              <button aria-label="下一页" disabled={page * 20 >= table.total} onClick={() => setPage(page + 1)}>
                <ChevronRight size={16} />
              </button>
            </div>
          </>
        ) : (
          <p>读取中…</p>
        )
      ) : file.kind === 'binary' ? (
        <div className="previewFallback">
          <p>该格式仅支持下载原件。</p>
          <button className="primary" onClick={() => onDownload(file)}>
            <Download size={16} /> 下载原件
          </button>
        </div>
      ) : !media ? (
        <p>读取中…</p>
      ) : file.kind === 'text' ? (
        <>
          <small>{file.bytes > 65536 ? '仅显示前 64 KiB，完整内容请下载原件' : '纯文本预览（完整内容）'}</small>
          <pre>{media}</pre>
        </>
      ) : file.kind === 'image' ? (
        <img src={media} alt={file.path} onError={fail} />
      ) : file.kind === 'video' ? (
        <video src={media} controls onError={fail} />
      ) : (
        <audio src={media} controls onError={fail} />
      )}
      <div className="previewFoot">
        <div className="mono muted">SHA-256 {file.sha256}</div>
        {!error && file.kind !== 'binary' && (
          <button className="compactBtn" onClick={() => onDownload(file)}>
            <Download size={15} /> 下载原件
          </button>
        )}
      </div>
    </Modal>
  )
}

function DictSelect({
  label,
  value,
  options,
  allowEmpty = false,
  emptyLabel = '请选择',
  onChange,
}: {
  label: string
  value: string
  options: DictOption[]
  allowEmpty?: boolean
  emptyLabel?: string
  onChange: (v: string) => void
}) {
  const hasCurrent = !value || options.some((o) => o.code === value || o.label === value)
  return (
    <label>
      {label}
      <select value={value} onChange={(e) => onChange(e.target.value)}>
        {allowEmpty && <option value="">{emptyLabel}</option>}
        {!hasCurrent && <option value={value}>{value}（历史值）</option>}
        {options.map((o) => (
          <option key={o.code} value={o.code}>
            {o.label}
          </option>
        ))}
      </select>
    </label>
  )
}

export function CardModal({
  workspaceId,
  card,
  close,
  saved,
}: {
  workspaceId: number
  card?: Card
  close: () => void
  saved: (datasetId: number, revId?: number) => void
}) {
  const [form, setForm] = useState({
    title: card?.title || '',
    slug: card?.slug || '',
    dataset_kind: card?.dataset_kind || 'RAW',
    master_domain: card?.master_domain || '',
    entity_key_field: card?.entity_key_field || '',
    modality: card?.modality || '表格',
    category: card?.category || '',
    task: card?.task || '',
    summary: card?.summary || '',
    readme_md: card?.readme_md || '',
    source: card?.source || '',
    license: card?.license || '',
    tags: card?.tags || '',
    change_summary: card?.change_summary || '',
  })
  const [dictOpts, setDictOpts] = useState<DictOptionsMap>({})
  const [customTag, setCustomTag] = useState('')
  const [slugEditable, setSlugEditable] = useState(false)
  const [schemas, setSchemas] = useState<{ id: number; name: string; code: string; published_version_id?: number; published_version?: number }[]>([])
  const [schemaVersionId, setSchemaVersionId] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)

  async function fetchSuggestedSlug(cat = '') {
    try {
      const res = await api<{ slug: string }>(`/workspaces/${workspaceId}/datasets/suggest-slug?category=${encodeURIComponent(cat)}`)
      setForm((prev) => ({ ...prev, slug: res.slug }))
    } catch {}
  }

  useEffect(() => {
    api<DictOptionsMap>(`/workspaces/${workspaceId}/dictionaries/options`)
      .then((opts) => {
        setDictOpts(opts)
        if (!card) {
          setForm((prev) => ({
            ...prev,
            modality: prev.modality || opts.ds_modality?.[0]?.code || '表格',
            category: prev.category || opts.ds_category?.[0]?.code || '',
            task: prev.task || opts.ds_task?.[0]?.code || '',
            source: prev.source || opts.ds_source?.[0]?.code || '',
            license: prev.license || opts.ds_license?.[0]?.code || '',
          }))
        }
      })
      .catch(() => {})
    if (!card) {
      fetchSuggestedSlug()
      api<typeof schemas>(`/workspaces/${workspaceId}/schemas`).then(setSchemas).catch(() => {})
    }
  }, [workspaceId, card])

  const selectedTags = form.tags
    .split(/[,，]/)
    .map((s) => s.trim())
    .filter(Boolean)

  function toggleTag(tag: string) {
    const set = new Set(selectedTags)
    if (set.has(tag)) set.delete(tag)
    else set.add(tag)
    setForm({ ...form, tags: [...set].join(',') })
  }

  function addCustomTag() {
    const t = customTag.trim()
    if (!t) return
    if (!selectedTags.includes(t)) {
      setForm({ ...form, tags: [...selectedTags, t].join(',') })
    }
    setCustomTag('')
  }

  async function submit(e: FormEvent) {
    e.preventDefault()
    setError('')
    setBusy(true)
    try {
      if (card) {
        await api(`/workspaces/${workspaceId}/datasets/${card.dataset_id}/revisions/${card.id}`, 'PATCH', {
          ...form,
          expected_generation: card.generation,
        })
        saved(card.dataset_id, card.id)
      } else {
        const res = await api<{ id: number; revision_id: number }>(`/workspaces/${workspaceId}/datasets`, 'POST', {
          ...form,
          schema_version_id: schemaVersionId ? Number(schemaVersionId) : null,
        })
        saved(res.id, res.revision_id)
      }
    } catch (err) {
      setError((err as Error).message)
      setBusy(false)
    }
  }

  const modalityOptions = dictOpts.ds_modality?.length
    ? dictOpts.ds_modality
    : Object.keys(modalityIcons).map((m, i) => ({ code: m, label: m, sort_order: i }))
  const categoryOptions = dictOpts.ds_category || []
  const taskOptions = dictOpts.ds_task || []
  const sourceOptions = dictOpts.ds_source || []
  const licenseOptions = dictOpts.ds_license || []
  const tagOptions = dictOpts.ds_tag || []
  const kindOptions = dictOpts.ds_kind?.length
    ? dictOpts.ds_kind
    : [
        { code: 'RAW', label: '原始数据集', sort_order: 10 },
        { code: 'DERIVED', label: 'AI治理派生数据集', sort_order: 20 },
        { code: 'MASTER_DATA', label: '主题主数据集', sort_order: 30 },
      ]
  const domainOptions = dictOpts.master_domain || []

  return (
    <Modal title={card ? '编辑数据集卡片' : '新建数据集'} close={close} wide>
      <form onSubmit={submit}>
        <div className="pair">
          <label>
            数据集名称 *
            <input required maxLength={100} value={form.title} onChange={(e) => setForm({ ...form, title: e.target.value })} placeholder="例如 城市地表调查" />
          </label>
          <div className="fieldBlock">
            <span className="fieldLabel">唯一标识 *（系统自动生成）</span>
            <div className="slugRow">
              <input
                aria-label="唯一标识"
                required
                readOnly={!card && !slugEditable}
                disabled={!!card}
                maxLength={96}
                value={form.slug}
                onChange={(e) => setForm({ ...form, slug: e.target.value })}
                placeholder="自动生成中…"
              />
              {!card && (
                <>
                  <button type="button" className="compactBtn" onClick={() => fetchSuggestedSlug(form.category)}>
                    重新生成
                  </button>
                  <button type="button" className="compactBtn" onClick={() => setSlugEditable((v) => !v)}>
                    {slugEditable ? '锁定' : '自定义'}
                  </button>
                </>
              )}
            </div>
          </div>
        </div>
        <div className="pair">
          <DictSelect
            label="主要模态（字典）"
            value={form.modality}
            options={modalityOptions}
            onChange={(v) => setForm({ ...form, modality: v })}
          />
          <DictSelect
            label="数据分类（字典）"
            value={form.category}
            options={categoryOptions}
            allowEmpty
            emptyLabel="未分类"
            onChange={(v) => setForm({ ...form, category: v })}
          />
        </div>
        <div className="pair">
          <DictSelect
            label="研究任务（字典）"
            value={form.task}
            options={taskOptions}
            allowEmpty
            emptyLabel="待选择任务"
            onChange={(v) => setForm({ ...form, task: v })}
          />
          {!card ? (
            <DictSelect
              label="数据集形态（字典）"
              value={form.dataset_kind}
              options={kindOptions}
              onChange={(v) => setForm({ ...form, dataset_kind: v as 'RAW' | 'DERIVED' | 'MASTER_DATA' })}
            />
          ) : (
            <DictSelect
              label="授权条件（字典）"
              value={form.license}
              options={licenseOptions}
              allowEmpty
              emptyLabel="待选择授权协议"
              onChange={(v) => setForm({ ...form, license: v })}
            />
          )}
        </div>
        {!card && form.dataset_kind === 'MASTER_DATA' && (
          <div className="pair">
            <DictSelect
              label="主数据主题域（字典）"
              value={form.master_domain}
              options={domainOptions}
              allowEmpty
              emptyLabel="请选择主题域"
              onChange={(v) => setForm({ ...form, master_domain: v })}
            />
            <label>
              实体主键字段
              <input value={form.entity_key_field} onChange={(e) => setForm({ ...form, entity_key_field: e.target.value })} placeholder="如 subject_id / device_id" />
            </label>
          </div>
        )}
        <div className="pair">
          <DictSelect
            label="数据来源（字典）"
            value={form.source}
            options={sourceOptions}
            allowEmpty
            emptyLabel="待选择数据来源"
            onChange={(v) => setForm({ ...form, source: v })}
          />
          {!card ? (
            <DictSelect
              label="授权条件（字典）"
              value={form.license}
              options={licenseOptions}
              allowEmpty
              emptyLabel="待选择授权协议"
              onChange={(v) => setForm({ ...form, license: v })}
            />
          ) : (
            <label>
              变更说明
              <input maxLength={500} value={form.change_summary} onChange={(e) => setForm({ ...form, change_summary: e.target.value })} placeholder="简述本版修改内容" />
            </label>
          )}
        </div>
        {!card && schemas.some((s) => s.published_version_id) && (
          <label>
            绑定规范模板（可选）
            <select value={schemaVersionId} onChange={(e) => setSchemaVersionId(e.target.value)}>
              <option value="">不绑定模板</option>
              {schemas
                .filter((s) => s.published_version_id)
                .map((s) => (
                  <option key={s.id} value={s.published_version_id}>
                    {s.name} ({s.code} v{s.published_version})
                  </option>
                ))}
            </select>
          </label>
        )}
        <div className="fieldBlock">
          <span className="fieldLabel">数据标签（点击字典标签多选，也可补充自定义标签）</span>
          <div className="tagPicker">
            <div className="tagChipRow">
              {tagOptions.map((o) => {
                const active = selectedTags.includes(o.code)
                return (
                  <button
                    key={o.code}
                    type="button"
                    className={`tagChip ${active ? 'selected' : ''}`}
                    onClick={() => toggleTag(o.code)}
                  >
                    {active ? '✓ ' : '+ '}{o.label}
                  </button>
                )
              })}
            </div>
            <div className="slugRow">
              <input
                value={customTag}
                onChange={(e) => setCustomTag(e.target.value)}
                placeholder="输入自定义标签后点击添加"
                onKeyDown={(e) => {
                  if (e.key === 'Enter') {
                    e.preventDefault()
                    addCustomTag()
                  }
                }}
              />
              <button type="button" className="compactBtn" onClick={addCustomTag}>添加标签</button>
            </div>
            {selectedTags.length > 0 && (
              <div className="tagChipRow">
                {selectedTags.map((t) => (
                  <button key={t} type="button" className="tagChip selected" onClick={() => toggleTag(t)}>
                    {t} ×
                  </button>
                ))}
              </div>
            )}
          </div>
        </div>
        <label>
          简介及用途
          <textarea rows={2} maxLength={2000} value={form.summary} onChange={(e) => setForm({ ...form, summary: e.target.value })} />
        </label>
        <div className="fieldBlock">
          <div className="labelRow">
            <span className="fieldLabel">数据集说明文档（Markdown，可选）</span>
            <button
              type="button"
              className="compactBtn"
              onClick={() => {
                const tpl = buildModelScopeTemplate(
                  {
                    title: form.title || '新数据集',
                    slug: form.slug || 'auto/slug',
                    summary: form.summary,
                    dataset_kind: form.dataset_kind as 'RAW' | 'DERIVED' | 'MASTER_DATA',
                    modality: form.modality,
                    category: form.category,
                    task: form.task,
                    source: form.source,
                    license: form.license,
                    owner_name: card?.owner_name || '当前成员',
                    number: card?.number || 1,
                    files: card?.files || 0,
                    bytes: card?.bytes || 0,
                    rows: card?.rows || 0,
                    updated_at: card?.updated_at || new Date().toISOString(),
                    dataset_id: card?.dataset_id || 0,
                  },
                  String(workspaceId),
                  'HarnessDG',
                )
                setForm({ ...form, readme_md: tpl })
              }}
            >
              <Sparkles size={13} /> 插入标准介绍模板
            </button>
          </div>
          <textarea aria-label="数据集说明文档" rows={5} maxLength={64000} value={form.readme_md} onChange={(e) => setForm({ ...form, readme_md: e.target.value })} placeholder="# 数据集说明&#10;- 采集背景&#10;- 字段解释&#10;- 推荐 AI 用法" />
        </div>
        {error && <p className="error">{error}</p>}
        <footer>
          <button type="button" onClick={close}>
            取消
          </button>
          <button className="primary" disabled={busy}>
            {card ? '保存修改' : '创建草稿'}
          </button>
        </footer>
      </form>
    </Modal>
  )
}

export function DatasetDetailPage({
  workspace,
  detail,
  refreshToken,
  onReload,
}: {
  workspace: Workspace
  detail: RevisionDetail
  refreshToken: number
  onReload: (datasetId: number, revId?: number) => void
}) {
  const { card: c, files, versions, blockers, batches, lineage } = detail
  const [tab, setTab] = useState<'overview' | 'files' | 'ai' | 'diff' | 'mrs' | 'quality' | 'audit'>('overview')
  const [autoEditReadme] = useState(() => {
    if (pendingEditReadmeDatasetId === c.dataset_id && c.state === 'DRAFT') {
      pendingEditReadmeDatasetId = null
      return true
    }
    return false
  })
  const [autoAiGenerate] = useState(() => {
    if (pendingAiGenerateDatasetId === c.dataset_id && c.state === 'DRAFT') {
      pendingAiGenerateDatasetId = null
      return true
    }
    return false
  })
  const [aiSearch, setAiSearch] = useState('')
  const [aiFilters, setAiFilters] = useState<{ field: string; op: string; value: string }[]>([
    { field: '', op: 'eq', value: '' },
  ])
  const [aiSelect, setAiSelect] = useState('')
  const [aiGroupBy, setAiGroupBy] = useState('')
  const [aiAggOp, setAiAggOp] = useState<'count' | 'min' | 'max' | 'avg'>('count')
  const [aiAggField, setAiAggField] = useState('')
  const [aiOffset, setAiOffset] = useState(0)
  const [aiResult, setAiResult] = useState<AiQueryResponse>()
  const [aiBusy, setAiBusy] = useState(false)
  const [group, setGroup] = useState('')
  const [fileSearch, setFileSearch] = useState('')
  const [modal, setModal] = useState<'' | 'edit' | 'upload' | 'reject' | 'withdraw' | 'sdk'>('')
  const [preview, setPreview] = useState<Asset>()
  const [diff, setDiff] = useState<DiffResult>()
  const [reason, setReason] = useState('')
  const [modalErr, setModalErr] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [schemas, setSchemas] = useState<{ id: number; name: string; code: string; published_version_id?: number; published_version?: number }[]>([])
  const [upgradeSvId, setUpgradeSvId] = useState('')
  const [upgradeErr, setUpgradeErr] = useState('')

  const isEditor = workspace.roles.includes('editor')
  const isReviewer = workspace.roles.includes('reviewer')
  const isDraft = isEditor && c.state === 'DRAFT' && !c.archived
  const baseRev = `/workspaces/${workspace.id}/datasets/${c.dataset_id}/revisions/${c.id}`

  useEffect(() => {
    if (tab === 'diff') {
      api<DiffResult>(`${baseRev}/diff`).then(setDiff).catch((e) => setError(e.message))
    }
    if (tab === 'quality' && isDraft) {
      api<typeof schemas>(`/workspaces/${workspace.id}/schemas`).then(setSchemas).catch(() => {})
    }
  }, [tab, baseRev, isDraft, workspace.id, refreshToken])

  const hashCounts = new Map<string, number>()
  files.forEach((f) => hashCounts.set(f.sha256, (hashCounts.get(f.sha256) || 0) + 1))
  const dupHashes = new Set([...hashCounts.entries()].filter(([, n]) => n > 1).map(([h]) => h))

  const filteredFiles = files.filter((f) => {
    if (group && group !== `${f.subset} / ${f.split}`) return false
    const kw = fileSearch.trim().toLowerCase()
    if (!kw) return true
    return `${f.path} ${f.subset} ${f.split} ${f.batch_code || ''}`.toLowerCase().includes(kw)
  })
  const filePager = useClientPagination(filteredFiles, 10)

  const diffRows = [
    ...(diff?.added || []).map((f) => ({ kind: 'added' as const, file: f })),
    ...(diff?.replaced || []).map((f) => ({ kind: 'replaced' as const, file: f })),
    ...(diff?.removed || []).map((f) => ({ kind: 'removed' as const, file: f })),
  ]
  const diffPager = useClientPagination(diffRows, 15)

  async function runAction(url: string, body?: unknown, keepRev = false) {
    setError('')
    setBusy(true)
    try {
      const res = await api<{ id?: number }>(url, 'POST', body)
      setModal('')
      setReason('')
      onReload(c.dataset_id, keepRev ? c.id : res?.id)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
    }
  }

  async function downloadFile(file: Asset) {
    setError('')
    try {
      const blob = await api<Blob>(`${baseRev}/files/${file.id}/content`, 'GET', undefined, { raw: true })
      const a = document.createElement('a')
      a.href = URL.createObjectURL(blob)
      a.download = file.path.split('/').pop() || file.path
      a.click()
      setTimeout(() => URL.revokeObjectURL(a.href), 10000)
    } catch (e) {
      setError((e as Error).message)
    }
  }

  async function removeEntry(file: Asset) {
    if (!confirm(`从当前草稿移除 ${file.path}？`)) return
    setError('')
    setBusy(true)
    try {
      await api(`${baseRev}/changes`, 'POST', {
        expected_generation: c.generation,
        remove_entry_ids: [file.entry_id],
      })
      onReload(c.dataset_id, c.id)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
    }
  }

  async function uploadDirect(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    setModalErr('')
    setBusy(true)
    try {
      await api(`${baseRev}/files`, 'POST', new FormData(e.currentTarget))
      setModal('')
      onReload(c.dataset_id, c.id)
    } catch (err) {
      setModalErr((err as Error).message)
    } finally {
      setBusy(false)
    }
  }

  const headerTags = (c.tags || '')
    .split(/[,，]/)
    .map((t) => t.trim())
    .filter(Boolean)

  return (
    <div className="pageStack">
      <div className="pageHead">
        <div>
          <div className="inline">
            <Mark kind={c.modality} />
            <h1>{c.title}</h1>
            <StateBadge state={c.state} archived={c.archived} />
            <span className={`kindBadge ${c.dataset_kind || 'RAW'}`} style={{ marginLeft: 0 }}>
              {datasetKindLabels[c.dataset_kind || 'RAW'] || c.dataset_kind || '原始数据'}
            </span>
            {c.dataset_kind === 'MASTER_DATA' && c.master_domain && (
              <span className="pill neutral">主题域: {c.master_domain}</span>
            )}
            <span className="pill neutral">gen {c.generation}</span>
          </div>
          <p className="inline" style={{ marginTop: 6, gap: 6 }}>
            <code>{c.slug}</code>
            <CopyButton text={c.slug} label="复制标识" compact />
            <span>· {c.owner_name} · <span className="nowrap">{date(c.updated_at)} 更新</span></span>
          </p>
          <div className="headerTagStrip">
            {c.category && <span className="metaPill cat">{c.category}</span>}
            {c.modality && <span className="metaPill">{c.modality}</span>}
            {c.task && <span className="metaPill">{c.task}</span>}
            {c.license && <span className="metaPill">{c.license}</span>}
            {c.source && <span className="metaPill">{c.source}</span>}
            {headerTags.map((t) => (
              <span key={t} className="tagBadge">{t}</span>
            ))}
          </div>
        </div>
        <fieldset disabled={busy} className="btnRow">
          <select
            aria-label="选择版本"
            value={c.id}
            onChange={(e) => onReload(c.dataset_id, Number(e.target.value))}
          >
            {versions.map((v) => (
              <option key={v.id} value={v.id}>
                v{v.number} · {states[v.state]}
              </option>
            ))}
          </select>
          <button onClick={() => setModal('sdk')}>SDK 命令</button>
          {isDraft && (
            <>
              <button onClick={() => setModal('edit')}>
                <Pencil size={15} /> 编辑卡片
              </button>
              <button className="primary" onClick={() => (blockers.length ? setTab('quality') : runAction(`${baseRev}/submit`, undefined, true))}>
                提交审核
              </button>
            </>
          )}
          {isEditor && !c.archived && c.state === 'PUBLISHED' && (
            <button className="primary" onClick={() => runAction(`${baseRev}/fork`, { note: `基于 v${c.number} 派生` })}>
              <GitFork size={15} /> {versions[0].id === c.id ? '新建版本' : '回退派生此版'}
            </button>
          )}
          {isReviewer && !c.archived && c.state === 'REVIEW' && (
            <>
              <button onClick={() => { setReason(''); setModalErr(''); setModal('reject') }}>
                <Undo2 size={15} /> 退回修改
              </button>
              <button className="primary" onClick={() => confirm(`确认核对来源、授权、差异并发布 v${c.number}？`) && runAction(`${baseRev}/publish`, undefined, true)}>
                <Check size={15} /> 审核发布
              </button>
            </>
          )}
          {isReviewer && !c.archived && c.state === 'PUBLISHED' && (
            <button onClick={() => { setReason(''); setModalErr(''); setModal('withdraw') }}>
              <ShieldAlert size={15} /> 撤回版本
            </button>
          )}
          {isReviewer && (
            <button
              onClick={() =>
                confirm(c.archived ? '确认恢复该数据集？（已撤回版本仍保持撤回）' : '归档后将阻断全部版本读写与新任务。确认归档？') &&
                runAction(`/workspaces/${workspace.id}/datasets/${c.dataset_id}/${c.archived ? 'restore' : 'archive'}`, undefined, true)
              }
            >
              {c.archived ? <ArchiveRestore size={15} /> : <Archive size={15} />}
              {c.archived ? '恢复' : '归档'}
            </button>
          )}
        </fieldset>
      </div>

      {error && <p className="error">{error}</p>}
      <BranchBar
        workspaceId={workspace.id}
        datasetId={c.dataset_id}
        currentRevisionId={c.id}
        isEditor={isEditor}
        onSelectRevision={(revId) => onReload(c.dataset_id, revId)}
      />
      {c.note && <p className="callout">审核备注：{c.note}</p>}
      {c.withdraw_reason && <p className="error">撤回原因：{c.withdraw_reason}</p>}

      <div className="kpiStrip card">
        <div>
          <small>逻辑文件</small>
          <div className="kpiValueRow">
            <b>{c.files.toLocaleString()}</b>
            <small>{size(c.bytes)}</small>
          </div>
        </div>
        <div><small>结构化行</small><b>{c.rows.toLocaleString()}</b></div>
        <div><small>已关联样本</small><b>{c.samples ? c.samples.toLocaleString() : '未统计'}</b></div>
        <div><small>发布阻断项</small><b>{blockers.length}</b></div>
      </div>

      <nav className="tabs">
        <button className={tab === 'overview' ? 'active' : ''} onClick={() => setTab('overview')}>数据集介绍</button>
        <button className={tab === 'files' ? 'active' : ''} onClick={() => setTab('files')}>
          数据文件与预览 <span>{files.length}</span>
        </button>
        <button className={tab === 'ai' ? 'active' : ''} onClick={() => setTab('ai')}>血缘与 AI 探索</button>
        <button className={tab === 'diff' ? 'active' : ''} onClick={() => setTab('diff')}>版本对比</button>
        <button className={tab === 'mrs' ? 'active' : ''} onClick={() => setTab('mrs')}>合并请求</button>
        <button className={tab === 'quality' ? 'active' : ''} onClick={() => setTab('quality')}>
          质量与字典 {(blockers.length > 0 || c.missing_rows + c.duplicate_rows > 0) && <i className="dot" />}
        </button>
        <button className={tab === 'audit' ? 'active' : ''} onClick={() => setTab('audit')}>操作记录</button>
      </nav>

      {tab === 'overview' && (
        <DatasetIntroView
          workspace={workspace}
          card={c}
          files={files}
          versions={versions}
          batches={batches}
          lineage={lineage}
          isDraft={isDraft}
          isEditor={isEditor}
          busy={busy}
          initialEditReadme={autoEditReadme}
          initialAiGenerate={autoAiGenerate}
          onOpenFile={setPreview}
          onSwitchTab={setTab}
          onOpenSdk={() => setModal('sdk')}
          onReload={onReload}
          onForkAndEditReadme={() => {
            pendingEditReadmeDatasetId = c.dataset_id
            runAction(`${baseRev}/fork`, { note: `基于 v${c.number} 派生以编辑说明文档` })
          }}
          onForkAndAiGenerate={() => {
            pendingAiGenerateDatasetId = c.dataset_id
            runAction(`${baseRev}/fork`, { note: `基于 v${c.number} 派生以 AI 自动生成说明文档` })
          }}
          onSaveReadme={async (md) => {
            setBusy(true)
            setError('')
            try {
              await api(`${baseRev}/readme`, 'PUT', { readme_md: md, expected_generation: c.generation })
              onReload(c.dataset_id, c.id)
            } catch (e) {
              setError((e as Error).message)
              throw e
            } finally {
              setBusy(false)
            }
          }}
        />
      )}

      {tab === 'files' && (
        <section className="card">
          <div className="cardHead">
            <div className="inline" style={{ gap: 8, flexWrap: 'wrap' }}>
              <select
                aria-label="筛选子集和分片"
                value={group}
                onChange={(e) => {
                  setGroup(e.target.value)
                  filePager.setPage(1)
                }}
              >
                <option value="">全部子集与分片</option>
                {[...new Set(files.map((f) => `${f.subset} / ${f.split}`))].map((g) => (
                  <option key={g}>{g}</option>
                ))}
              </select>
              <input
                type="search"
                aria-label="搜索文件"
                placeholder="模糊搜索文件路径或批次号"
                value={fileSearch}
                onChange={(e) => {
                  setFileSearch(e.target.value)
                  filePager.setPage(1)
                }}
                style={{ width: 220 }}
              />
            </div>
            {isDraft && (
              <button className="primary" onClick={() => { setModalErr(''); setModal('upload') }}>
                <UploadCloud size={16} /> 上传文件
              </button>
            )}
          </div>
          {filteredFiles.length ? (
            <>
              <div className="scroll">
                <table className="filetable">
                  <thead>
                    <tr>
                      <th>逻辑路径</th>
                      <th>子集 / 分片</th>
                      <th>大小</th>
                      <th>结构化行</th>
                      <th>批次</th>
                      <th>操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    {filePager.pageItems.map((f) => (
                      <tr key={f.entry_id}>
                        <td>
                          <button className="textLink inline" disabled={c.archived || c.state === 'WITHDRAWN'} onClick={() => setPreview(f)}>
                            <FileText size={15} /> {f.path}
                          </button>
                        </td>
                        <td>{f.subset} / {f.split}</td>
                        <td>{size(f.bytes)}</td>
                        <td>{f.row_count || '—'}</td>
                        <td>{f.batch_code ? <code>{f.batch_code}</code> : '—'}</td>
                        <td className="nowrap">
                          <button className="icon" title="下载原件" aria-label="下载原件" disabled={c.archived || c.state === 'WITHDRAWN'} onClick={() => downloadFile(f)}>
                            <Download size={16} />
                          </button>
                          {isDraft && (
                            <button className="icon" title="从草稿移除" aria-label="从草稿移除" disabled={busy} onClick={() => removeEntry(f)}>
                              <Trash2 size={16} />
                            </button>
                          )}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              <Pagination page={filePager.page} pageSize={filePager.pageSize} total={filePager.total} unit="个文件" onChange={filePager.onPageChange} />
            </>
          ) : (
            <div className="blank">
              <FilePlus2 size={32} />
              <b>{files.length ? '未找到匹配文件' : '暂无已登记文件'}</b>
              <span>{files.length ? '请调整筛选条件或清空关键词。' : isDraft ? '点击「上传文件」直传，或使用 hdg push 批量/分块入湖。' : '此版本暂无文件。'}</span>
            </div>
          )}
          {c.archived && <p className="warning" style={{ margin: 16 }}>已归档，恢复后可读取文件。</p>}
          {c.state === 'WITHDRAWN' && <p className="error" style={{ margin: 16 }}>此版本已撤回，禁止读取原件与续传。</p>}
        </section>
      )}

      {tab === 'diff' && (
        <div className="pageStack">
          {diff ? (
            <>
              <div className="kpiStrip card">
                <div><small>新增文件</small><b>{diff.added_count.toLocaleString()}</b></div>
                <div><small>替换文件</small><b>{diff.replaced_count.toLocaleString()}</b></div>
                <div><small>移除文件</small><b>{diff.removed_count.toLocaleString()}</b></div>
                <div><small>发布阻断项</small><b>{diff.blocker_count}</b></div>
              </div>
              <section className="card">
                <div className="scroll">
                  <table>
                    <thead>
                      <tr>
                        <th>本次变化</th>
                        <th>逻辑路径 / 内容</th>
                        <th>核验结果</th>
                      </tr>
                    </thead>
                    <tbody>
                      {diffPager.pageItems.map(({ kind, file: f }) => (
                        <tr key={kind[0] + f.entry_id}>
                          <td>
                            <span className={`pill ${kind === 'added' ? 'mint' : kind === 'replaced' ? 'amber' : 'rose'}`}>
                              {kind === 'added' ? '新增' : kind === 'replaced' ? '替换' : '移除'}
                            </span>
                          </td>
                          <td>
                            {kind === 'removed'
                              ? f.path
                              : `${f.path} · ${size(f.bytes)}${kind === 'added' && f.row_count ? ` · ${f.row_count} 行` : ''}`}
                          </td>
                          <td>
                            <span className={`pill ${kind === 'removed' ? 'neutral' : 'mint'}`}>
                              {kind === 'added' ? '摘要一致' : kind === 'replaced' ? '新摘要已确认' : '仅从本版解除'}
                            </span>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
                {diffRows.length ? (
                  <Pagination page={diffPager.page} pageSize={diffPager.pageSize} total={diffPager.total} unit="项变更" pageSizeOptions={[15, 30, 50]} onChange={diffPager.onPageChange} />
                ) : (
                  <div className="blank">与父版本相比文件清单无变化</div>
                )}
              </section>
              <div className="calloutRow">
                <b>变更说明</b>
                <span>{diff.change_summary || '审核通过前，读者仍使用上一可用发布版。'}</span>
              </div>
            </>
          ) : (
            <p>加载对比中…</p>
          )}
        </div>
      )}

      {tab === 'ai' && (
        <div className="pageStack">
          <div className="lineageGrid">
            <section className="card pad">
              <h2>上游来源血缘（{lineage?.upstream?.length || 0}）</h2>
              {lineage?.upstream?.length ? (
                <ul>
                  {lineage.upstream.map((edge) => (
                    <li key={edge.id} style={{ marginTop: 8 }}>
                      <button className="textLink inline" onClick={() => onReload(edge.dataset_id, edge.revision_id || undefined)}>
                        {edge.title} ({edge.slug})
                      </button>{' '}
                      <small className="muted">v{edge.version_number || '?'} · {edge.relation_type}</small>
                    </li>
                  ))}
                </ul>
              ) : (
                <p className="muted" style={{ marginTop: 8 }}>无上游血缘（原始采集数据集）。</p>
              )}
            </section>
            <section className="card pad">
              <h2>下游派生 / 主数据（{lineage?.downstream?.length || 0}）</h2>
              {lineage?.downstream?.length ? (
                <ul>
                  {lineage.downstream.map((edge) => (
                    <li key={edge.id} style={{ marginTop: 8 }}>
                      <button className="textLink inline" onClick={() => onReload(edge.dataset_id, edge.revision_id || undefined)}>
                        {edge.title} ({edge.slug})
                      </button>{' '}
                      <span className={`kindBadge ${edge.dataset_kind || 'DERIVED'}`}>
                        {datasetKindLabels[edge.dataset_kind || 'DERIVED'] || edge.dataset_kind}
                      </span>
                    </li>
                  ))}
                </ul>
              ) : (
                <p className="muted" style={{ marginTop: 8 }}>尚未被 AI 治理任务派生为新数据集或主题主数据。</p>
              )}
            </section>
          </div>

          <section className="card pad">
            <h2 style={{ marginBottom: 10 }}>AI 友好结构化探索查询（多条件组合 / 投影 / 聚合 / 分页）</h2>
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              <div className="aiQueryBar">
                <input placeholder="全局关键词检索（可选）" value={aiSearch} onChange={(e) => setAiSearch(e.target.value)} />
                <input placeholder="返回列投影（逗号分隔，如 id,score）" value={aiSelect} onChange={(e) => setAiSelect(e.target.value)} />
                <input placeholder="分组字段 group_by（可选）" value={aiGroupBy} onChange={(e) => setAiGroupBy(e.target.value)} />
                <select aria-label="聚合函数" value={aiAggOp} onChange={(e) => setAiAggOp(e.target.value as 'count' | 'min' | 'max' | 'avg')}>
                  <option value="count">count</option>
                  <option value="min">min</option>
                  <option value="max">max</option>
                  <option value="avg">avg</option>
                </select>
                {aiAggOp !== 'count' && (
                  <input placeholder="聚合字段" value={aiAggField} onChange={(e) => setAiAggField(e.target.value)} />
                )}
              </div>
              {aiFilters.map((flt, idx) => (
                <div key={idx} className="aiQueryBar" style={{ alignItems: 'center' }}>
                  <input
                    placeholder="字段名（如 class_code）"
                    value={flt.field}
                    onChange={(e) => setAiFilters((prev) => prev.map((x, i) => (i === idx ? { ...x, field: e.target.value } : x)))}
                  />
                  <select
                    aria-label="比较运算符"
                    value={flt.op}
                    onChange={(e) => setAiFilters((prev) => prev.map((x, i) => (i === idx ? { ...x, op: e.target.value } : x)))}
                  >
                    <option value="eq">等于 (eq)</option>
                    <option value="neq">不等于 (neq)</option>
                    <option value="in">集合 (in, 逗号分隔)</option>
                    <option value="contains">包含 (contains)</option>
                    <option value="gt">&gt; (gt)</option>
                    <option value="gte">≥ (gte)</option>
                    <option value="lt">&lt; (lt)</option>
                    <option value="lte">≤ (lte)</option>
                    <option value="is_null">为空 (is_null)</option>
                    <option value="not_null">非空 (not_null)</option>
                  </select>
                  {flt.op !== 'is_null' && flt.op !== 'not_null' && (
                    <input
                      placeholder={flt.op === 'in' ? '值1,值2,值3' : '比较值'}
                      value={flt.value}
                      onChange={(e) => setAiFilters((prev) => prev.map((x, i) => (i === idx ? { ...x, value: e.target.value } : x)))}
                    />
                  )}
                  <button
                    type="button"
                    className="btn ghost sm"
                    onClick={() => setAiFilters((prev) => (prev.length > 1 ? prev.filter((_, i) => i !== idx) : [{ field: '', op: 'eq', value: '' }]))}
                  >
                    移除
                  </button>
                </div>
              ))}
              <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
                <button type="button" className="btn ghost sm" onClick={() => setAiFilters((prev) => [...prev, { field: '', op: 'eq', value: '' }])}>
                  + 添加筛选条件
                </button>
                <button
                  className="primary"
                  disabled={aiBusy}
                  onClick={async () => {
                    setAiBusy(true)
                    setError('')
                    setAiOffset(0)
                    try {
                      const filters = aiFilters
                        .filter((f) => f.field.trim())
                        .map((f) => ({
                          field: f.field.trim(),
                          op: f.op,
                          value: f.op === 'in' ? f.value.split(',').map((s) => s.trim()).filter(Boolean) : f.value,
                        }))
                      const select = aiSelect.split(',').map((s) => s.trim()).filter(Boolean)
                      const agg = aiGroupBy.trim()
                        ? { op: aiAggOp, ...(aiAggOp !== 'count' ? { field: aiAggField.trim() } : {}) }
                        : undefined
                      const res = await api<AiQueryResponse>(
                        `/workspaces/${workspace.id}/ai/datasets/${c.dataset_id}/query`,
                        'POST',
                        { revision_id: c.id, search: aiSearch, filters, select, group_by: aiGroupBy.trim(), agg, limit: 20, offset: 0 },
                      )
                      setAiResult(res)
                    } catch (e) {
                      setError((e as Error).message)
                    } finally {
                      setAiBusy(false)
                    }
                  }}
                >
                  {aiBusy ? '查询中…' : '执行 AI 探索查询'}
                </button>
              </div>
            </div>
            {aiResult && (
              <div style={{ marginTop: 14 }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
                  <p className="muted">
                    命中 <b>{aiResult.total_matched}</b> 条，返回 <b>{aiResult.returned}</b> 条（偏移 {aiOffset}），耗时 {aiResult.execution_ms} ms
                  </p>
                  {aiResult.total_matched > 20 && (
                    <div style={{ display: 'flex', gap: 6 }}>
                      <button
                        type="button"
                        className="btn ghost sm"
                        disabled={aiBusy || aiOffset === 0}
                        onClick={async () => {
                          const next = Math.max(0, aiOffset - 20)
                          setAiBusy(true)
                          try {
                            const filters = aiFilters.filter((f) => f.field.trim()).map((f) => ({
                              field: f.field.trim(), op: f.op,
                              value: f.op === 'in' ? f.value.split(',').map((s) => s.trim()).filter(Boolean) : f.value,
                            }))
                            const select = aiSelect.split(',').map((s) => s.trim()).filter(Boolean)
                            const res = await api<AiQueryResponse>(`/workspaces/${workspace.id}/ai/datasets/${c.dataset_id}/query`, 'POST',
                              { revision_id: c.id, search: aiSearch, filters, select, group_by: aiGroupBy.trim(), limit: 20, offset: next })
                            setAiOffset(next)
                            setAiResult(res)
                          } catch (e) { setError((e as Error).message) } finally { setAiBusy(false) }
                        }}
                      >上一页</button>
                      <button
                        type="button"
                        className="btn ghost sm"
                        disabled={aiBusy || aiOffset + 20 >= aiResult.total_matched}
                        onClick={async () => {
                          const next = aiOffset + 20
                          setAiBusy(true)
                          try {
                            const filters = aiFilters.filter((f) => f.field.trim()).map((f) => ({
                              field: f.field.trim(), op: f.op,
                              value: f.op === 'in' ? f.value.split(',').map((s) => s.trim()).filter(Boolean) : f.value,
                            }))
                            const select = aiSelect.split(',').map((s) => s.trim()).filter(Boolean)
                            const res = await api<AiQueryResponse>(`/workspaces/${workspace.id}/ai/datasets/${c.dataset_id}/query`, 'POST',
                              { revision_id: c.id, search: aiSearch, filters, select, group_by: aiGroupBy.trim(), limit: 20, offset: next })
                            setAiOffset(next)
                            setAiResult(res)
                          } catch (e) { setError((e as Error).message) } finally { setAiBusy(false) }
                        }}
                      >下一页</button>
                    </div>
                  )}
                </div>
                {aiResult.groups?.length > 0 && (
                  <div className="scroll" style={{ marginTop: 10 }}>
                    <table>
                      <thead><tr><th>分组值</th><th>记录数</th><th>聚合值</th></tr></thead>
                      <tbody>
                        {aiResult.groups.map((g, idx) => (
                          <tr key={idx}><td>{g.group_key}</td><td>{g.row_count}</td><td>{String(g.value)}</td></tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
                {aiResult.rows?.length > 0 && (
                  <div className="scroll" style={{ marginTop: 10 }}>
                    <table>
                      <thead><tr>{aiResult.columns.map((col) => <th key={col}>{col}</th>)}</tr></thead>
                      <tbody>
                        {aiResult.rows.map((r, ri) => (
                          <tr key={ri}>{aiResult.columns.map((col) => <td key={col}>{String(r[col] ?? '')}</td>)}</tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
              </div>
            )}
            <pre className="cmdBlock" style={{ marginTop: 14 }}>{`# CLI / AI Agent 直接调用示例\nhdg ai profile ${c.slug} --workspace ${workspace.code} --json\nhdg ai query ${c.slug} --workspace ${workspace.code} --limit 20 --json`}</pre>
          </section>
        </div>
      )}

      {tab === 'mrs' && (
        <MergeRequestsPanel
          workspaceId={workspace.id}
          datasetId={c.dataset_id}
          isEditor={isEditor}
          isReviewer={isReviewer}
          onMerged={(newRevId) => onReload(c.dataset_id, newRevId)}
        />
      )}

      {tab === 'quality' && (
        <section className="card pad">
          <div className="qualityHead">
            <ShieldCheck size={18} />
            <strong>发布门槛与质量检查</strong>
          </div>
          {blockers.length ? (
            blockers.map((b) => (
              <div className="issueLine" key={b}>
                <CircleAlert size={16} /> {b}
              </div>
            ))
          ) : (
            <div className="goodLine">
              <Check size={16} /> 卡片必填项、非空清单与文件去重检查通过
            </div>
          )}
          <p style={{ marginTop: 10 }}>
            包含空值的记录 <b>{c.missing_rows}</b> 行 · 文件内重复记录 <b>{c.duplicate_rows}</b> 行
          </p>

          <QualityGatePanel
            workspaceId={workspace.id}
            datasetId={c.dataset_id}
            revisionId={c.id}
            isReviewer={isReviewer}
          />

          {isDraft && schemas.some((s) => s.published_version_id) && (
            <div className="upgradeBar">
              <select value={upgradeSvId} onChange={(e) => setUpgradeSvId(e.target.value)}>
                <option value="">选择要绑定/升级的规范模板…</option>
                {schemas
                  .filter((s) => s.published_version_id)
                  .map((s) => (
                    <option key={s.id} value={s.published_version_id}>
                      {s.name} ({s.code} v{s.published_version})
                    </option>
                  ))}
              </select>
              <button
                disabled={!upgradeSvId || busy}
                onClick={async () => {
                  setUpgradeErr('')
                  try {
                    await api(`${baseRev}/changes`, 'POST', {
                      expected_generation: c.generation,
                      upgrade_schema_version_id: Number(upgradeSvId),
                    })
                    onReload(c.dataset_id, c.id)
                  } catch (e) {
                    setUpgradeErr((e as Error).message)
                  }
                }}
              >
                校验并切换规范
              </button>
              {upgradeErr && <p className="error" style={{ width: '100%' }}>{upgradeErr}</p>}
            </div>
          )}

          <div className="scroll" style={{ marginTop: 16 }}>
            <table>
              <thead>
                <tr><th>文件</th><th>空值行</th><th>重复行</th><th>SHA-256</th></tr>
              </thead>
              <tbody>
                {files.map((f) => (
                  <tr key={f.entry_id}>
                    <td>
                      {f.path}
                      {dupHashes.has(f.sha256) && <span className="pill rose" style={{ marginLeft: 8 }}>内容重复 · Q04</span>}
                    </td>
                    <td>{f.row_count ? f.missing_rows : '—'}</td>
                    <td>{f.row_count ? f.duplicate_rows : '—'}</td>
                    <td className="mono">{f.sha256}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </section>
      )}

      {tab === 'audit' && <HistoryTable workspaceId={workspace.id} datasetId={c.dataset_id} refresh={refreshToken} />}

      {modal === 'edit' && (
        <CardModal
          workspaceId={workspace.id}
          card={c}
          close={() => setModal('')}
          saved={(did, rid) => {
            setModal('')
            onReload(did, rid)
          }}
        />
      )}

      {modal === 'upload' && (
        <Modal title={`直传文件到 v${c.number} 草稿`} close={() => setModal('')}>
          <form onSubmit={uploadDirect}>
            <label className="dropBox">
              <UploadCloud size={26} />
              <span>选择本地文件（单文件上限 64 MiB）</span>
              <input type="file" name="file" required />
            </label>
            <div className="pair">
              <label>
                子集 (subset)
                <input name="subset" defaultValue="default" required />
              </label>
              <label>
                用途 (split)
                <select name="split">
                  <option value="train">train</option>
                  <option value="validation">validation</option>
                  <option value="test">test</option>
                  <option value="other">other</option>
                </select>
              </label>
            </div>
            <label>
              样本 ID（可选）
              <input name="sampleId" placeholder="如 E000001" />
            </label>
            <small>支持 64 MiB 以内快速直传；更大文件或目录请直接使用下方分片拖拽上传。</small>
            <ChunkUploader
              workspaceId={workspace.id}
              datasetId={c.dataset_id}
              revisionId={c.id}
              generation={c.generation}
              subset="default"
              split="other"
              onDone={() => {
                setModal('')
                onReload(c.dataset_id, c.id)
              }}
              onError={(msg) => setModalErr(msg)}
            />
            {modalErr && <p className="error">{modalErr}</p>}
            <footer>
              <button type="button" onClick={() => setModal('')}>取消</button>
              <button className="primary" disabled={busy}>{busy ? '导入中…' : '上传并检查'}</button>
            </footer>
          </form>
        </Modal>
      )}

      {(modal === 'reject' || modal === 'withdraw') && (
        <Modal title={modal === 'reject' ? '退回修改' : `撤回已发布版本 v${c.number}`} close={() => setModal('')}>
          <form
            onSubmit={async (e) => {
              e.preventDefault()
              if (!reason.trim()) {
                setModalErr('请输入原因')
                return
              }
              setModalErr('')
              setBusy(true)
              try {
                await api(`${baseRev}/${modal}`, 'POST', { note: reason.trim() })
                setModal('')
                setReason('')
                onReload(c.dataset_id, c.id)
              } catch (err) {
                setModalErr((err as Error).message)
              } finally {
                setBusy(false)
              }
            }}
          >
            <label>
              {modal === 'reject' ? '退回原因 *' : '撤回原因 *'}
              <textarea rows={4} maxLength={500} value={reason} onChange={(e) => { setReason(e.target.value); setModalErr('') }} />
            </label>
            <div className="labelRow">
              <small>{modal === 'reject' ? '退回后草稿代次递增，原审核结论失效。' : '撤回后立即停止新下载与续传，默认指针自动回指上一可用发布版。'}</small>
              <small>{reason.length} / 500</small>
            </div>
            {modalErr && <p className="error">{modalErr}</p>}
            <footer>
              <button type="button" onClick={() => setModal('')}>取消</button>
              <button className="primary" disabled={busy}>{modal === 'reject' ? '确认退回' : '确认撤回'}</button>
            </footer>
          </form>
        </Modal>
      )}

      {modal === 'sdk' && (
        <Modal title="CLI / SDK 命令" close={() => setModal('')}>
          <small>按本版本拉取数据（固定版本 + 断点续传 + SHA-256 校验）：</small>
          <pre className="cmdBlock">{`hdg pull ${c.slug} --workspace ${workspace.code} --version v${c.number} --out ./local/v${c.number} --resume\nhdg verify ./local/v${c.number}`}</pre>
          <small style={{ marginTop: 12 }}>向草稿批量上传目录（自动小文件打包与 8 MiB 分块续传）：</small>
          <pre className="cmdBlock">{`hdg check ./east_batch --mode append\nhdg push ./east_batch --dataset ${c.slug} --workspace ${workspace.code} --strategy auto`}</pre>
          <footer>
            <button className="primary" onClick={() => setModal('')}>关闭</button>
          </footer>
        </Modal>
      )}

      {preview && (
        <PreviewModal
          workspaceId={workspace.id}
          datasetId={c.dataset_id}
          revId={c.id}
          file={preview}
          close={() => setPreview(undefined)}
          onDownload={downloadFile}
        />
      )}
    </div>
  )
}
