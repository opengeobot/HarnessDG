import { FormEvent, ReactNode, useEffect, useState } from 'react'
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
  Trash2,
  Undo2,
  UploadCloud,
} from 'lucide-react'
import {
  AiQueryResponse,
  api,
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
import { HistoryTable, Mark, Modal, modalityIcons, StateBadge } from './shared'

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
      } else if (file.kind !== 'binary') {
        const blob = await api<Blob>(`${basePath}/content`, 'GET', undefined, { raw: true })
        if (!active) return
        if (file.kind === 'text') {
          const bytes = new Uint8Array(await blob.slice(0, 65536).arrayBuffer())
          let end = bytes.length
          if (blob.size > 65536 && end > 0) {
            let i = end - 1
            while (i >= 0 && (bytes[i] & 0xc0) === 0x80) i--
            if (i >= 0) {
              const b = bytes[i]
              const need = (b & 0xe0) === 0xc0 ? 2 : (b & 0xf0) === 0xe0 ? 3 : (b & 0xf8) === 0xf0 ? 4 : 1
              if (end - i < need) end = i
            }
          }
          if (active) setMedia(new TextDecoder('utf-8').decode(bytes.subarray(0, end)))
        } else {
          const ext = file.path.split('.').pop()?.toLowerCase() || ''
          const mime = file.kind + '/' + (ext === 'jpg' ? 'jpeg' : ext === 'mp3' ? 'mpeg' : ext)
          url = URL.createObjectURL(blob.slice(0, blob.size, mime))
          setMedia(url)
        }
      }
    }
    load().catch((e) => active && setError(e.message))
    return () => {
      active = false
      if (url) URL.revokeObjectURL(url)
    }
  }, [basePath, file.kind, file.path, file.row_count, page])

  const fields = Object.keys(table?.rows[0] || {})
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
            <footer>
              <small>
                第 {page} / {Math.ceil(table.total / 20)} 页 · 共 {table.total.toLocaleString()} 条
              </small>
              <button aria-label="上一页" disabled={page === 1} onClick={() => setPage(page - 1)}>
                <ChevronLeft size={16} />
              </button>
              <button aria-label="下一页" disabled={page * 20 >= table.total} onClick={() => setPage(page + 1)}>
                <ChevronRight size={16} />
              </button>
            </footer>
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

function SimpleMarkdown({ content }: { content: string }) {
  if (!content.trim()) {
    return <p className="muted">暂无数据集说明文档。编辑草稿后可在此维护 Markdown 文档。</p>
  }
  const lines = content.replace(/\r\n/g, '\n').split('\n')
  const blocks: ReactNode[] = []
  let i = 0
  while (i < lines.length) {
    const line = lines[i]
    if (line.startsWith('```')) {
      const codeLines: string[] = []
      i++
      while (i < lines.length && !lines[i].startsWith('```')) {
        codeLines.push(lines[i])
        i++
      }
      blocks.push(<pre key={`pre-${i}`}><code>{codeLines.join('\n')}</code></pre>)
      i++
      continue
    }
    if (line.startsWith('|') && i + 1 < lines.length && lines[i + 1].includes('---')) {
      const header = line.split('|').map((s) => s.trim()).filter(Boolean)
      i += 2
      const rows: string[][] = []
      while (i < lines.length && lines[i].startsWith('|')) {
        rows.push(lines[i].split('|').map((s) => s.trim()).filter(Boolean))
        i++
      }
      blocks.push(
        <div className="scroll" key={`tbl-${i}`}>
          <table>
            <thead><tr>{header.map((h, idx) => <th key={idx}>{h}</th>)}</tr></thead>
            <tbody>{rows.map((r, ri) => <tr key={ri}>{r.map((cell, ci) => <td key={ci}>{cell}</td>)}</tr>)}</tbody>
          </table>
        </div>,
      )
      continue
    }
    if (line.startsWith('### ')) {
      blocks.push(<h3 key={`h3-${i}`}>{line.slice(4)}</h3>)
    } else if (line.startsWith('## ')) {
      blocks.push(<h2 key={`h2-${i}`}>{line.slice(3)}</h2>)
    } else if (line.startsWith('# ')) {
      blocks.push(<h1 key={`h1-${i}`}>{line.slice(2)}</h1>)
    } else if (line.startsWith('- ') || line.startsWith('* ')) {
      const items: string[] = []
      while (i < lines.length && (lines[i].startsWith('- ') || lines[i].startsWith('* '))) {
        items.push(lines[i].slice(2))
        i++
      }
      blocks.push(<ul key={`ul-${i}`}>{items.map((it, idx) => <li key={idx}>{it}</li>)}</ul>)
      continue
    } else if (line.trim()) {
      blocks.push(<p key={`p-${i}`}>{line}</p>)
    }
    i++
  }
  return <div className="mdDoc">{blocks}</div>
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
          <label>
            唯一标识 *（系统自动生成）
            <div className="slugRow">
              <input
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
          </label>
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
        <label>
          数据标签（点击字典标签多选，也可补充自定义标签）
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
        </label>
        <label>
          简介及用途
          <textarea rows={2} maxLength={2000} value={form.summary} onChange={(e) => setForm({ ...form, summary: e.target.value })} />
        </label>
        <label>
          数据集说明文档（Markdown，可选）
          <textarea rows={4} maxLength={64000} value={form.readme_md} onChange={(e) => setForm({ ...form, readme_md: e.target.value })} placeholder="# 数据集说明&#10;- 采集背景&#10;- 字段解释&#10;- 推荐 AI 用法" />
        </label>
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
  const [tab, setTab] = useState<'files' | 'readme' | 'ai' | 'diff' | 'card' | 'quality' | 'audit'>('files')
  const [readmeEdit, setReadmeEdit] = useState(false)
  const [readmeDraft, setReadmeDraft] = useState(c.readme_md || '')
  const [aiSearch, setAiSearch] = useState('')
  const [aiField, setAiField] = useState('')
  const [aiOp, setAiOp] = useState('eq')
  const [aiValue, setAiValue] = useState('')
  const [aiGroupBy, setAiGroupBy] = useState('')
  const [aiResult, setAiResult] = useState<AiQueryResponse>()
  const [aiBusy, setAiBusy] = useState(false)
  const [group, setGroup] = useState('')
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

  return (
    <div className="pageStack">
      <div className="pageHead">
        <div>
          <div className="inline">
            <Mark kind={c.modality} />
            <h1>{c.title}</h1>
            <StateBadge state={c.state} archived={c.archived} />
            <span className="pill neutral">gen {c.generation}</span>
          </div>
          <p>
            <code>{c.slug}</code> · {c.owner_name} · <span className="nowrap">{date(c.updated_at)} 更新</span>
          </p>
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
      {c.note && <p className="callout">审核备注：{c.note}</p>}
      {c.withdraw_reason && <p className="error">撤回原因：{c.withdraw_reason}</p>}

      <div className="kpiStrip card">
        <div><small>逻辑文件</small><b>{c.files.toLocaleString()}</b></div>
        <div><small>结构化行</small><b>{c.rows.toLocaleString()}</b></div>
        <div><small>已关联样本</small><b>{c.samples ? c.samples.toLocaleString() : '未统计'}</b></div>
        <div><small>发布阻断项</small><b>{blockers.length}</b></div>
      </div>

      <nav className="tabs">
        <button className={tab === 'files' ? 'active' : ''} onClick={() => setTab('files')}>文件与预览</button>
        <button className={tab === 'readme' ? 'active' : ''} onClick={() => { setReadmeDraft(c.readme_md || ''); setTab('readme') }}>说明文档</button>
        <button className={tab === 'ai' ? 'active' : ''} onClick={() => setTab('ai')}>血缘与 AI 探索</button>
        <button className={tab === 'diff' ? 'active' : ''} onClick={() => setTab('diff')}>版本对比</button>
        <button className={tab === 'card' ? 'active' : ''} onClick={() => setTab('card')}>数据集卡片</button>
        <button className={tab === 'quality' ? 'active' : ''} onClick={() => setTab('quality')}>
          质量与字典 {(blockers.length > 0 || c.missing_rows + c.duplicate_rows > 0) && <i className="dot" />}
        </button>
        <button className={tab === 'audit' ? 'active' : ''} onClick={() => setTab('audit')}>操作记录</button>
      </nav>

      {tab === 'files' && (
        <section className="card">
          <div className="cardHead">
            <select aria-label="筛选子集和分片" value={group} onChange={(e) => setGroup(e.target.value)}>
              <option value="">全部子集与分片</option>
              {[...new Set(files.map((f) => `${f.subset} / ${f.split}`))].map((g) => (
                <option key={g}>{g}</option>
              ))}
            </select>
            {isDraft && (
              <button className="primary" onClick={() => { setModalErr(''); setModal('upload') }}>
                <UploadCloud size={16} /> 上传文件
              </button>
            )}
          </div>
          {files.length ? (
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
                  {files
                    .filter((f) => !group || group === `${f.subset} / ${f.split}`)
                    .map((f) => (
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
          ) : (
            <div className="blank">
              <FilePlus2 size={32} />
              <b>暂无已登记文件</b>
              <span>{isDraft ? '点击「上传文件」直传，或使用 hdg push 批量/分块入湖。' : '此版本暂无文件。'}</span>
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
                      {diff.added.map((f) => (
                        <tr key={'a' + f.entry_id}>
                          <td><span className="pill mint">新增</span></td>
                          <td>{f.path} · {size(f.bytes)} {f.row_count ? `· ${f.row_count} 行` : ''}</td>
                          <td><span className="pill mint">摘要一致</span></td>
                        </tr>
                      ))}
                      {diff.replaced.map((f) => (
                        <tr key={'r' + f.entry_id}>
                          <td><span className="pill amber">替换</span></td>
                          <td>{f.path} · {size(f.bytes)}</td>
                          <td><span className="pill mint">新摘要已确认</span></td>
                        </tr>
                      ))}
                      {diff.removed.map((f) => (
                        <tr key={'d' + f.entry_id}>
                          <td><span className="pill rose">移除</span></td>
                          <td>{f.path}</td>
                          <td><span className="pill neutral">仅从本版解除</span></td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
                {!diff.added.length && !diff.replaced.length && !diff.removed.length && (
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

      {tab === 'readme' && (
        <section className="card pad">
          <div className="cardHead" style={{ padding: '0 0 12px 0', marginBottom: 14 }}>
            <strong>数据集说明文档（Markdown）</strong>
            {isDraft && !readmeEdit && (
              <button onClick={() => { setReadmeDraft(c.readme_md || ''); setReadmeEdit(true) }}>
                编辑说明文档
              </button>
            )}
          </div>
          {readmeEdit ? (
            <div>
              <textarea
                aria-label="数据集说明文档编辑器"
                rows={12}
                style={{ width: '100%', fontFamily: 'ui-monospace, monospace' }}
                value={readmeDraft}
                onChange={(e) => setReadmeDraft(e.target.value)}
                placeholder="# 数据集说明&#10;&#10;## 数据背景&#10;..."
              />
              <div className="btnRow" style={{ marginTop: 12, justifyContent: 'flex-end' }}>
                <button onClick={() => setReadmeEdit(false)}>取消</button>
                <button
                  className="primary"
                  disabled={busy}
                  onClick={async () => {
                    setBusy(true)
                    setError('')
                    try {
                      await api(`${baseRev}/readme`, 'PUT', { readme_md: readmeDraft, expected_generation: c.generation })
                      setReadmeEdit(false)
                      onReload(c.dataset_id, c.id)
                    } catch (e) {
                      setError((e as Error).message)
                    } finally {
                      setBusy(false)
                    }
                  }}
                >
                  保存说明文档
                </button>
              </div>
            </div>
          ) : (
            <SimpleMarkdown content={c.readme_md || ''} />
          )}
        </section>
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
            <h2 style={{ marginBottom: 10 }}>AI 友好结构化探索查询</h2>
            <div className="aiQueryBar">
              <input placeholder="关键词检索（可选）" value={aiSearch} onChange={(e) => setAiSearch(e.target.value)} />
              <input placeholder="字段名（如 class_code）" value={aiField} onChange={(e) => setAiField(e.target.value)} />
              <select aria-label="比较运算符" value={aiOp} onChange={(e) => setAiOp(e.target.value)}>
                <option value="eq">等于 (eq)</option>
                <option value="contains">包含 (contains)</option>
                <option value="gte">≥ (gte)</option>
                <option value="lte">≤ (lte)</option>
                <option value="not_null">非空</option>
              </select>
              <input placeholder="比较值" value={aiValue} onChange={(e) => setAiValue(e.target.value)} />
              <input placeholder="分组字段（可选）" value={aiGroupBy} onChange={(e) => setAiGroupBy(e.target.value)} />
              <button
                className="primary"
                disabled={aiBusy}
                onClick={async () => {
                  setAiBusy(true)
                  setError('')
                  try {
                    const filters = aiField.trim()
                      ? [{ field: aiField.trim(), op: aiOp, value: aiValue }]
                      : []
                    const res = await api<AiQueryResponse>(
                      `/workspaces/${workspace.id}/ai/datasets/${c.dataset_id}/query`,
                      'POST',
                      { revision_id: c.id, search: aiSearch, filters, group_by: aiGroupBy.trim(), limit: 20 },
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
            {aiResult && (
              <div style={{ marginTop: 14 }}>
                <p className="muted">
                  命中 <b>{aiResult.total_matched}</b> 条，返回 <b>{aiResult.returned}</b> 条，耗时 {aiResult.execution_ms} ms
                </p>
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

      {tab === 'card' && (
        <section className="card pad">
          <h2>数据集说明</h2>
          <p>{c.summary || '请补充简介及用途'}</p>
          <dl>
            <div><dt>唯一标识</dt><dd><code>{c.slug}</code></dd></div>
            <div><dt>数据集形态</dt><dd>{datasetKindLabels[c.dataset_kind || 'RAW'] || c.dataset_kind || '原始数据'}{c.master_domain ? ` · ${c.master_domain} (${c.entity_key_field})` : ''}</dd></div>
            <div><dt>数据分类</dt><dd>{c.category || '未分类'}</dd></div>
            <div><dt>主要模态</dt><dd>{c.modality}</dd></div>
            <div><dt>研究任务</dt><dd>{c.task || '待填写'}</dd></div>
            <div><dt>来源</dt><dd>{c.source || '待填写'}</dd></div>
            <div><dt>授权条件</dt><dd>{c.license || '待填写'}</dd></div>
            <div><dt>标签</dt><dd>{c.tags ? c.tags.split(/[,，]/).map((t) => t.trim()).filter(Boolean).map((t) => <span key={t} className="tagBadge">{t}</span>) : '—'}</dd></div>
            <div><dt>清单摘要</dt><dd className="mono">{c.manifest_digest || '—'}</dd></div>
            <div><dt>规范摘要</dt><dd className="mono">{c.spec_digest || '历史未绑定'}</dd></div>
          </dl>
          {batches.length > 0 && (
            <>
              <h2 style={{ marginTop: 24 }}>入湖批次</h2>
              <div className="scroll">
                <table>
                  <thead>
                    <tr><th>批次号</th><th>来源说明</th><th>文件数</th><th>行数</th><th>代次</th><th>时间</th></tr>
                  </thead>
                  <tbody>
                    {batches.map((b) => (
                      <tr key={b.id}>
                        <td><code>{b.code}</code></td>
                        <td>{b.source_label || '—'}</td>
                        <td>{b.file_count}</td>
                        <td>{b.row_count}</td>
                        <td>gen {b.new_generation}</td>
                        <td>{date(b.created_at)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </>
          )}
        </section>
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
            <small>大文件或超过 500 个小文件的目录，请使用「SDK 命令」通过 hdg push 打包/分块续传。</small>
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
