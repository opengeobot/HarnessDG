import { FormEvent, useEffect, useState } from 'react'
import { ArrowLeft, Check, GitFork, Plus, Sparkles, Trash2 } from 'lucide-react'
import {
  api,
  date,
  DictOptionsMap,
  MasterDataModel,
  MasterDataModelVersion,
  MasterModelAttribute,
  PageResponse,
} from './api'
import { Modal, Pagination, useClientPagination } from './shared'

type ModelDetail = {
  model: MasterDataModel
  versions: MasterDataModelVersion[]
  datasets: { dataset_id: number; slug: string; title: string; revision_id: number; archived: boolean; model_version?: number }[]
  jobs: { id: string; code: string; name: string; state: string; created_at: string; model_version?: number }[]
}

const DATA_TYPES: MasterModelAttribute['data_type'][] = ['string', 'integer', 'float', 'boolean', 'date', 'datetime', 'json']

export function MasterModelsPanel({
  workspaceId,
  canEdit,
  options,
  onOpenDataset,
  onTotalChange,
}: {
  workspaceId: number
  canEdit: boolean
  options: DictOptionsMap
  onOpenDataset: (did: number, rid?: number) => void
  onTotalChange?: (total: number) => void
}) {
  const [models, setModels] = useState<MasterDataModel[]>([])
  const [total, setTotal] = useState(0)
  const [page, setPage] = useState(1)
  const [pageSize, setPageSize] = useState(10)
  const [selectedId, setSelectedId] = useState<number | null>(null)
  const [detail, setDetail] = useState<ModelDetail | null>(null)
  const [search, setSearch] = useState('')
  const [debouncedSearch, setDebouncedSearch] = useState('')
  const [showCreate, setShowCreate] = useState(false)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')

  useEffect(() => {
    const t = setTimeout(() => {
      setDebouncedSearch(search.trim())
      setPage(1)
    }, 200)
    return () => clearTimeout(t)
  }, [search])

  async function loadList(overridePage?: number, overrideSize?: number) {
    setError('')
    try {
      const params = new URLSearchParams({
        page: String(overridePage ?? page),
        page_size: String(overrideSize ?? pageSize),
      })
      if (debouncedSearch) params.set('q', debouncedSearch)
      const res = await api<PageResponse<MasterDataModel>>(`/workspaces/${workspaceId}/ai/master-models?${params}`)
      setModels(res.items)
      setTotal(res.total)
      if (!debouncedSearch) onTotalChange?.(res.total)
      if (res.page !== (overridePage ?? page)) setPage(res.page)
    } catch (e) {
      setError((e as Error).message)
    }
  }

  async function loadDetail(mid: number) {
    setError('')
    try {
      const d = await api<ModelDetail>(`/workspaces/${workspaceId}/ai/master-models/${mid}`)
      setDetail(d)
      setSelectedId(mid)
    } catch (e) {
      setError((e as Error).message)
    }
  }

  useEffect(() => {
    setSelectedId(null)
    setDetail(null)
    setPage(1)
  }, [workspaceId])

  useEffect(() => {
    loadList()
  }, [workspaceId, debouncedSearch, page, pageSize])

  if (selectedId && detail) {
    return (
      <ModelDetailView
        workspaceId={workspaceId}
        detail={detail}
        canEdit={canEdit}
        onBack={() => {
          setSelectedId(null)
          setDetail(null)
          loadList()
        }}
        onUpdated={(d, msg) => {
          setDetail(d)
          if (msg) setNotice(msg)
          loadList()
        }}
        onOpenDataset={onOpenDataset}
      />
    )
  }

  const filtered = models

  return (
    <div className="pageStack">
      {error && <p className="error">{error}</p>}
      {notice && <p className="callout">{notice}</p>}

      <div className="toolbar">
        <div className="searchBox">
          <input
            aria-label="搜索主数据模型"
            type="search"
            placeholder="搜索模型名称、编码、主题域或主键字段"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
          />
        </div>
        {canEdit && (
          <button className="primary" onClick={() => setShowCreate(true)}>
            <Plus size={15} /> 新建主数据模型
          </button>
        )}
      </div>

      <section className="card">
        <div className="cardHead">
          <strong>主数据模型目录（{total}）</strong>
          <small className="muted">主题主数据集（MDM）遵循已发布模型版本，支持属性维护、AI 辅助建模与版本追溯。</small>
        </div>
        {filtered.length ? (
          <>
            <div className="scroll">
              <table>
                <thead>
                  <tr>
                    <th>模型名称 / 编码</th>
                    <th>主题域</th>
                    <th>实体主键</th>
                    <th>已发布 / 草稿版本</th>
                    <th>属性数</th>
                    <th>引用数据集 / 任务</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {filtered.map((m) => (
                    <tr key={m.id}>
                      <td>
                        <b>{m.name}</b>
                        <small><code>{m.code}</code></small>
                      </td>
                      <td><span className="metaPill cat">{m.master_domain}</span></td>
                      <td><code>{m.entity_key_field}</code></td>
                      <td>
                        {m.published_version ? (
                          <span className="pill mint">v{m.published_version} · 已发布</span>
                        ) : (
                          <span className="pill neutral">未发布</span>
                        )}
                        {m.draft_version && (
                          <span className="pill amber" style={{ marginLeft: 6 }}>v{m.draft_version} · 草稿</span>
                        )}
                      </td>
                      <td>{m.attribute_count ?? 0}</td>
                      <td>{m.usage_dataset_count ?? 0} 数据集 / {m.usage_job_count ?? 0} 任务</td>
                      <td className="nowrap">
                        <button className="compactBtn" onClick={() => loadDetail(m.id)}>
                          维护模型与版本
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <Pagination
              page={page}
              pageSize={pageSize}
              total={total}
              unit="个模型"
              onChange={(nextPage, nextSize) => {
                setPage(nextSize !== pageSize ? 1 : nextPage)
                setPageSize(nextSize)
              }}
            />
          </>
        ) : (
          <div className="blank">
            <b>暂无主数据模型</b>
            <span>点击「新建主数据模型」定义标准实体字段与融合规则。</span>
          </div>
        )}
      </section>

      {showCreate && (
        <CreateModelModal
          workspaceId={workspaceId}
          options={options}
          close={() => setShowCreate(false)}
          created={(d) => {
            setShowCreate(false)
            setDetail(d)
            setSelectedId(d.model.id)
            setNotice(`已创建主数据模型 ${d.model.code}（草稿 v1）`)
            loadList()
          }}
        />
      )}
    </div>
  )
}

function CreateModelModal({
  workspaceId,
  options,
  close,
  created,
}: {
  workspaceId: number
  options: DictOptionsMap
  close: () => void
  created: (detail: ModelDetail) => void
}) {
  const domains = options.master_domain || []
  const [name, setName] = useState('')
  const [code, setCode] = useState('')
  const [domain, setDomain] = useState(domains[0]?.code || 'specimen')
  const [keyField, setKeyField] = useState('specimen_id')
  const [desc, setDesc] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  async function submit(e: FormEvent) {
    e.preventDefault()
    setBusy(true)
    setError('')
    try {
      const res = await api<ModelDetail>(`/workspaces/${workspaceId}/ai/master-models`, 'POST', {
        name,
        code,
        master_domain: domain,
        entity_key_field: keyField,
        description: desc,
      })
      created(res)
    } catch (err) {
      setError((err as Error).message)
      setBusy(false)
    }
  }

  return (
    <Modal title="新建主数据模型 (MDM)" close={close}>
      <form onSubmit={submit}>
        <div className="pair">
          <label>
            模型名称 *
            <input required value={name} onChange={(e) => setName(e.target.value)} placeholder="如 生物标本主数据模型" />
          </label>
          <label>
            模型编码 *（小写字母/数字/下划线）
            <input required value={code} onChange={(e) => setCode(e.target.value)} placeholder="如 specimen_master" />
          </label>
        </div>
        <div className="pair">
          <label>
            主数据主题域（字典）
            <select
              value={domain}
              onChange={(e) => {
                const v = e.target.value
                setDomain(v)
                setKeyField(`${v}_id`)
              }}
            >
              {domains.map((o) => (
                <option key={o.code} value={o.code}>{o.label} ({o.code})</option>
              ))}
              {!domains.some((o) => o.code === domain) && <option value={domain}>{domain}</option>}
            </select>
          </label>
          <label>
            实体主键字段 *
            <input required value={keyField} onChange={(e) => setKeyField(e.target.value)} placeholder="如 specimen_id" />
          </label>
        </div>
        <label>
          模型说明
          <textarea rows={3} value={desc} onChange={(e) => setDesc(e.target.value)} placeholder="描述主数据实体的业务边界、来源与治理标准" />
        </label>
        {error && <p className="error">{error}</p>}
        <footer>
          <button type="button" onClick={close}>取消</button>
          <button className="primary" disabled={busy}>{busy ? '创建中…' : '创建模型草稿 v1'}</button>
        </footer>
      </form>
    </Modal>
  )
}

function ModelDetailView({
  workspaceId,
  detail,
  canEdit,
  onBack,
  onUpdated,
  onOpenDataset,
}: {
  workspaceId: number
  detail: ModelDetail
  canEdit: boolean
  onBack: () => void
  onUpdated: (d: ModelDetail, notice?: string) => void
  onOpenDataset: (did: number, rid?: number) => void
}) {
  const { model, versions, datasets, jobs } = detail
  const dsPager = useClientPagination(datasets, 10)
  const verPager = useClientPagination(versions, 10)
  const [activeVerId, setActiveVerId] = useState<number>(versions[0]?.id || 0)
  const [subTab, setSubTab] = useState<'attrs' | 'rules' | 'history'>('attrs')
  const [publishOpen, setPublishOpen] = useState(false)
  const [publishNote, setPublishNote] = useState('')
  const [aiHint, setAiHint] = useState('')
  const [aiLoading, setAiLoading] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')

  const activeVer = versions.find((v) => v.id === activeVerId) || versions[0]
  const isDraft = canEdit && activeVer?.state === 'DRAFT'

  const [keyField, setKeyField] = useState(activeVer?.entity_key_field || model.entity_key_field)
  const [attrs, setAttrs] = useState<MasterModelAttribute[]>(activeVer?.attributes || [])
  const [trimWs, setTrimWs] = useState<boolean>(activeVer?.matching_rules?.trim_whitespace !== false)
  const [normCase, setNormCase] = useState<string>(activeVer?.matching_rules?.normalize_case || 'upper')
  const [defaultStrategy, setDefaultStrategy] = useState<string>(activeVer?.survivorship_rules?.default_strategy || 'latest_non_null')
  const [maxNullRate, setMaxNullRate] = useState<number>(activeVer?.quality_rules?.max_null_rate ?? 0.5)
  const [changeNote, setChangeNote] = useState<string>(activeVer?.change_note || '')

  useEffect(() => {
    if (!versions.some((v) => v.id === activeVerId) && versions[0]) {
      setActiveVerId(versions[0].id)
    }
  }, [versions])

  useEffect(() => {
    if (!activeVer) return
    setKeyField(activeVer.entity_key_field)
    setAttrs(activeVer.attributes.map((a) => ({ ...a, aliases: [...(a.aliases || [])] })))
    setTrimWs(activeVer.matching_rules?.trim_whitespace !== false)
    setNormCase(activeVer.matching_rules?.normalize_case || 'upper')
    setDefaultStrategy(activeVer.survivorship_rules?.default_strategy || 'latest_non_null')
    setMaxNullRate(activeVer.quality_rules?.max_null_rate ?? 0.5)
    setChangeNote(activeVer.change_note || '')
  }, [activeVer?.id, activeVer?.spec_digest])

  async function saveDraft() {
    if (!activeVer) return
    setBusy(true)
    setError('')
    setNotice('')
    try {
      const updated = await api<ModelDetail>(
        `/workspaces/${workspaceId}/ai/master-models/${model.id}/versions/${activeVer.id}`,
        'PUT',
        {
          entity_key_field: keyField,
          attributes: attrs,
          matching_rules: { trim_whitespace: trimWs, normalize_case: normCase, duplicate_action: 'merge' },
          survivorship_rules: { default_strategy: defaultStrategy, field_strategies: {} },
          quality_rules: { require_entity_key: true, max_null_rate: Number(maxNullRate) },
          change_note: changeNote,
        },
      )
      setNotice(`已保存 v${activeVer.version} 草稿`)
      onUpdated(updated)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
    }
  }

  async function publishDraft() {
    if (!activeVer) return
    setBusy(true)
    setError('')
    try {
      const updated = await api<ModelDetail>(
        `/workspaces/${workspaceId}/ai/master-models/${model.id}/versions/${activeVer.id}/publish`,
        'POST',
        { change_note: publishNote || changeNote },
      )
      setPublishOpen(false)
      setPublishNote('')
      setNotice(`已发布主数据模型 ${model.code} v${activeVer.version}`)
      onUpdated(updated)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
    }
  }

  async function forkNewVersion() {
    if (!activeVer) return
    setBusy(true)
    setError('')
    try {
      const updated = await api<ModelDetail>(
        `/workspaces/${workspaceId}/ai/master-models/${model.id}/fork`,
        'POST',
        { base_version_id: activeVer.id, change_note: `基于 v${activeVer.version} 派生演进草稿` },
      )
      const newest = updated.versions[0]
      if (newest) setActiveVerId(newest.id)
      setNotice(`已派生新草稿版本 v${newest?.version}`)
      onUpdated(updated)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
    }
  }

  async function aiSuggest() {
    if (!activeVer) return
    setAiLoading(true)
    setError('')
    setNotice('')
    try {
      const res = await api<{
        llm_used: boolean
        model: string
        latency_ms: number
        attributes: MasterModelAttribute[]
        rationale: string
      }>(`/workspaces/${workspaceId}/ai/master-models/${model.id}/versions/${activeVer.id}/ai-suggest`, 'POST', {
        hint: aiHint,
      })
      setAttrs(res.attributes)
      setNotice(
        res.llm_used
          ? `AI 模型 (${res.model}, ${res.latency_ms}ms) 已推荐 ${res.attributes.length} 个属性：${res.rationale}。请审核后点击「保存草稿」。`
          : `已生成 ${res.attributes.length} 个推荐属性（规则兜底）。请审核后点击「保存草稿」。`,
      )
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setAiLoading(false)
    }
  }

  function addAttribute() {
    setAttrs((prev) => [
      ...prev,
      { name: `field_${prev.length + 1}`, label: '新属性', data_type: 'string', is_key: false, required: false, dict_code: '', aliases: [], description: '' },
    ])
  }

  return (
    <div className="pageStack">
      <div className="pageHead">
        <div>
          <button className="compactBtn" onClick={onBack} style={{ marginBottom: 8 }}>
            <ArrowLeft size={14} /> 返回模型目录
          </button>
          <div className="inline">
            <h1>{model.name}</h1>
            <span className="metaPill cat">{model.master_domain}</span>
            {activeVer && (
              <span className={`pill ${activeVer.state === 'PUBLISHED' ? 'mint' : activeVer.state === 'DRAFT' ? 'amber' : 'neutral'}`}>
                v{activeVer.version} · {activeVer.state === 'PUBLISHED' ? '已发布' : activeVer.state === 'DRAFT' ? '草稿' : '已停用'}
              </span>
            )}
          </div>
          <p><code>{model.code}</code> · 主键 <code>{keyField}</code> · {model.description || '无补充说明'}</p>
        </div>
        <div className="btnRow">
          <select aria-label="选择模型版本" value={activeVer?.id || ''} onChange={(e) => setActiveVerId(Number(e.target.value))}>
            {versions.map((v) => (
              <option key={v.id} value={v.id}>
                v{v.version} · {v.state === 'PUBLISHED' ? '已发布' : v.state === 'DRAFT' ? '草稿' : '已停用'}
              </option>
            ))}
          </select>
          {isDraft && (
            <>
              <button disabled={busy} onClick={saveDraft}>保存草稿</button>
              <button className="primary" disabled={busy} onClick={() => setPublishOpen(true)}>
                <Check size={14} /> 发布此版本
              </button>
            </>
          )}
          {canEdit && activeVer?.state === 'PUBLISHED' && !versions.some((v) => v.state === 'DRAFT') && (
            <button className="primary" disabled={busy} onClick={forkNewVersion}>
              <GitFork size={14} /> 派生新版本
            </button>
          )}
        </div>
      </div>

      {error && <p className="error">{error}</p>}
      {notice && <p className="callout">{notice}</p>}

      <nav className="tabs">
        <button className={subTab === 'attrs' ? 'active' : ''} onClick={() => setSubTab('attrs')}>
          属性定义 ({attrs.length})
        </button>
        <button className={subTab === 'rules' ? 'active' : ''} onClick={() => setSubTab('rules')}>
          匹配、融合与质量规则
        </button>
        <button className={subTab === 'history' ? 'active' : ''} onClick={() => setSubTab('history')}>
          版本历史与引用影响
        </button>
      </nav>

      {subTab === 'attrs' && (
        <section className="card pad">
          {isDraft && (
            <div className="aiBanner">
              <div className="inline" style={{ flex: '1 1 300px' }}>
                <Sparkles size={15} />
                <input
                  style={{ flex: '1 1 260px' }}
                  placeholder="输入建模补充需求（如：增加院区、随访轮次、采样温度等字段）"
                  value={aiHint}
                  onChange={(e) => setAiHint(e.target.value)}
                />
              </div>
              <div className="inline">
                <button disabled={aiLoading} onClick={aiSuggest}>
                  <Sparkles size={14} /> {aiLoading ? 'AI 建模中…' : 'AI 辅助生成属性'}
                </button>
                <button onClick={addAttribute}>
                  <Plus size={14} /> 添加属性
                </button>
              </div>
            </div>
          )}

          <div className="scroll">
            <table className="attrTable">
              <thead>
                <tr>
                  <th>字段名</th>
                  <th>显示名</th>
                  <th>类型</th>
                  <th>主键</th>
                  <th>必填</th>
                  <th>同义词别名（逗号分隔）</th>
                  <th>说明</th>
                  {isDraft && <th>操作</th>}
                </tr>
              </thead>
              <tbody>
                {attrs.map((a, idx) => (
                  <tr key={idx}>
                    <td>
                      {isDraft ? (
                        <input
                          value={a.name}
                          onChange={(e) => {
                            const val = e.target.value
                            setAttrs((prev) => prev.map((x, i) => (i === idx ? { ...x, name: val } : x)))
                          }}
                        />
                      ) : (
                        <code>{a.name}</code>
                      )}
                    </td>
                    <td>
                      {isDraft ? (
                        <input
                          value={a.label}
                          onChange={(e) => {
                            const val = e.target.value
                            setAttrs((prev) => prev.map((x, i) => (i === idx ? { ...x, label: val } : x)))
                          }}
                        />
                      ) : (
                        a.label
                      )}
                    </td>
                    <td>
                      {isDraft ? (
                        <select
                          value={a.data_type}
                          onChange={(e) => {
                            const val = e.target.value as MasterModelAttribute['data_type']
                            setAttrs((prev) => prev.map((x, i) => (i === idx ? { ...x, data_type: val } : x)))
                          }}
                        >
                          {DATA_TYPES.map((t) => <option key={t} value={t}>{t}</option>)}
                        </select>
                      ) : (
                        <code>{a.data_type}</code>
                      )}
                    </td>
                    <td>
                      {a.is_key || a.name === keyField ? <span className="pill mint">主键</span> : '—'}
                    </td>
                    <td>
                      {isDraft ? (
                        <input
                          type="checkbox"
                          checked={a.required || a.is_key || a.name === keyField}
                          disabled={a.is_key || a.name === keyField}
                          onChange={(e) => {
                            const val = e.target.checked
                            setAttrs((prev) => prev.map((x, i) => (i === idx ? { ...x, required: val } : x)))
                          }}
                        />
                      ) : (
                        a.required ? '是' : '否'
                      )}
                    </td>
                    <td className="wrap">
                      {isDraft ? (
                        <input
                          value={(a.aliases || []).join(',')}
                          onChange={(e) => {
                            const val = e.target.value.split(/[,，;]/).map((s) => s.trim()).filter(Boolean)
                            setAttrs((prev) => prev.map((x, i) => (i === idx ? { ...x, aliases: val } : x)))
                          }}
                          placeholder="alias1, alias2"
                        />
                      ) : (
                        (a.aliases || []).length ? a.aliases.map((al) => <span key={al} className="tagBadge">{al}</span>) : '—'
                      )}
                    </td>
                    <td className="wrap">
                      {isDraft ? (
                        <input
                          value={a.description}
                          onChange={(e) => {
                            const val = e.target.value
                            setAttrs((prev) => prev.map((x, i) => (i === idx ? { ...x, description: val } : x)))
                          }}
                        />
                      ) : (
                        a.description || '—'
                      )}
                    </td>
                    {isDraft && (
                      <td>
                        <button
                          className="icon"
                          aria-label="删除属性"
                          disabled={a.name === keyField}
                          onClick={() => setAttrs((prev) => prev.filter((_, i) => i !== idx))}
                        >
                          <Trash2 size={15} />
                        </button>
                      </td>
                    )}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </section>
      )}

      {subTab === 'rules' && (
        <section className="card pad">
          <div className="pair">
            <label>
              实体主键字段
              <input disabled={!isDraft} value={keyField} onChange={(e) => setKeyField(e.target.value)} />
            </label>
            <label>
              主键大小写归一化
              <select disabled={!isDraft} value={normCase} onChange={(e) => setNormCase(e.target.value)}>
                <option value="upper">转大写（upper，推荐）</option>
                <option value="lower">转小写（lower）</option>
                <option value="none">保留原始（none）</option>
              </select>
            </label>
          </div>
          <div className="pair" style={{ marginTop: 12 }}>
            <label>
              默认冲突消解策略（Survivorship）
              <select disabled={!isDraft} value={defaultStrategy} onChange={(e) => setDefaultStrategy(e.target.value)}>
                <option value="latest_non_null">后入非空优先（latest_non_null）</option>
                <option value="first_non_null">先入非空优先（first_non_null）</option>
                <option value="most_complete">记录最完整优先（most_complete）</option>
              </select>
            </label>
            <label>
              非必填字段最大空值率告警阈值（0–1）
              <input
                disabled={!isDraft}
                type="number"
                step="0.05"
                min="0"
                max="1"
                value={maxNullRate}
                onChange={(e) => setMaxNullRate(Number(e.target.value))}
              />
            </label>
          </div>
          <label className="checkLine" style={{ marginTop: 12 }}>
            <input type="checkbox" disabled={!isDraft} checked={trimWs} onChange={(e) => setTrimWs(e.target.checked)} />
            <span>对齐前自动裁剪文本首尾空白字符（trim_whitespace）</span>
          </label>
          <label style={{ marginTop: 12 }}>
            本版变更说明
            <textarea disabled={!isDraft} rows={2} value={changeNote} onChange={(e) => setChangeNote(e.target.value)} />
          </label>
          {isDraft && (
            <div className="btnRow" style={{ marginTop: 14, justifyContent: 'flex-end' }}>
              <button className="primary" disabled={busy} onClick={saveDraft}>保存规则草稿</button>
            </div>
          )}
        </section>
      )}

      {subTab === 'history' && (
        <div className="pageStack">
          <section className="card">
            <div className="cardHead"><strong>模型版本历史（{versions.length}）</strong></div>
            <div className="scroll">
              <table>
                <thead>
                  <tr><th>版本</th><th>状态</th><th>主键</th><th>属性数</th><th>规范摘要</th><th>变更说明</th><th>发布时间</th></tr>
                </thead>
                <tbody>
                  {verPager.pageItems.map((v) => (
                    <tr key={v.id}>
                      <td><b>v{v.version}</b></td>
                      <td>
                        <span className={`pill ${v.state === 'PUBLISHED' ? 'mint' : v.state === 'DRAFT' ? 'amber' : 'neutral'}`}>
                          {v.state === 'PUBLISHED' ? '已发布' : v.state === 'DRAFT' ? '草稿' : '已停用'}
                        </span>
                      </td>
                      <td><code>{v.entity_key_field}</code></td>
                      <td>{v.attributes?.length ?? 0}</td>
                      <td className="mono">{v.spec_digest ? v.spec_digest.slice(0, 14) + '…' : '—'}</td>
                      <td className="wrap">{v.change_note || '—'}</td>
                      <td>{date(v.published_at || v.updated_at)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <Pagination page={verPager.page} pageSize={verPager.pageSize} total={verPager.total} unit="个版本" onChange={verPager.onPageChange} />
          </section>

          <section className="card">
            <div className="cardHead"><strong>受约束的主数据集（{datasets.length}）与治理任务（{jobs.length}）</strong></div>
            {datasets.length ? (
              <>
                <div className="scroll">
                  <table>
                    <thead><tr><th>主数据集</th><th>唯一标识</th><th>绑定模型版本</th></tr></thead>
                    <tbody>
                      {dsPager.pageItems.map((d) => (
                        <tr key={d.dataset_id}>
                          <td>
                            <button className="textLink" onClick={() => onOpenDataset(d.dataset_id, d.revision_id)}>
                              {d.title}
                            </button>
                          </td>
                          <td><code>{d.slug}</code></td>
                          <td>v{d.model_version ?? '?'}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
                <Pagination page={dsPager.page} pageSize={dsPager.pageSize} total={dsPager.total} unit="个数据集" onChange={dsPager.onPageChange} />
              </>
            ) : (
              <div className="blank">尚无主数据集绑定此模型。可在「治理任务维护 → 构建主题主数据集」中选择本模型。</div>
            )}
          </section>
        </div>
      )}

      {publishOpen && activeVer && (
        <Modal title={`发布主数据模型 ${model.code} v${activeVer.version}`} close={() => setPublishOpen(false)}>
          <form
            onSubmit={(e) => {
              e.preventDefault()
              publishDraft()
            }}
          >
            <p className="muted">发布后本版本规范与 SHA-256 摘要将冻结，后续修改需派生新版本；主题主数据治理任务可直接绑定此版本。</p>
            <label>
              发布变更说明
              <textarea rows={3} value={publishNote} onChange={(e) => setPublishNote(e.target.value)} placeholder="如 新增受试者随访站点与基线诊断同义词别名" />
            </label>
            <footer>
              <button type="button" onClick={() => setPublishOpen(false)}>取消</button>
              <button className="primary" disabled={busy}>确认发布</button>
            </footer>
          </form>
        </Modal>
      )}
    </div>
  )
}
