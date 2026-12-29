import { FormEvent, useEffect, useState } from 'react'
import { Download, Plus, Upload } from 'lucide-react'
import { api, date, PageResponse } from './api'
import { Modal, Pagination, useClientPagination } from './shared'

type DictSummary = {
  id: number
  code: string
  name: string
  category: string
  description: string
  structure: 'FLAT' | 'TREE'
  owner_name?: string
  published_version?: number | null
  draft_version?: number | null
  draft_version_id?: number | null
  ref_field_count: number
  updated_at?: string
}

type DictItem = {
  code: string
  label: string
  aliases: string
  parent_code: string
  sort_order: number
  status: 'ACTIVE' | 'DISABLED'
  description: string
  change?: string
  change_type?: string
}

type Impact = {
  dictionary_id: number
  dict_code: string
  dict_name: string
  version: number
  base_version?: number | null
  state: string
  items: DictItem[]
  newly_disabled_codes: string[]
  disabled_code_counts: Record<string, number>
  referencing_fields: { id: number; code: string; name: string }[]
  referencing_schemas: { id: number; code: string; name: string; version: number }[]
  affected_datasets: number
  affected_revisions: number
  active_upload_tasks: number
  affected_records: number
}

export function DictionaryPage({
  workspaceId,
  canManage,
}: {
  workspaceId: number
  canManage: boolean
}) {
  const [dicts, setDicts] = useState<DictSummary[]>([])
  const [dictsTotal, setDictsTotal] = useState(0)
  const [dictPage, setDictPage] = useState(1)
  const [dictPageSize, setDictPageSize] = useState(10)
  const [q, setQ] = useState('')
  const [debouncedQ, setDebouncedQ] = useState('')
  const [selectedId, setSelectedId] = useState<number>()
  const [createOpen, setCreateOpen] = useState(false)
  const [mode, setMode] = useState<'dicts' | 'fields' | 'schemas'>('dicts')
  const [fields, setFields] = useState<Record<string, unknown>[]>([])
  const [allFields, setAllFields] = useState<Record<string, unknown>[]>([])
  const [fieldsTotal, setFieldsTotal] = useState(0)
  const [fieldPage, setFieldPage] = useState(1)
  const [fieldPageSize, setFieldPageSize] = useState(10)
  const [schemas, setSchemas] = useState<Record<string, unknown>[]>([])
  const [schemasTotal, setSchemasTotal] = useState(0)
  const [schemaPage, setSchemaPage] = useState(1)
  const [schemaPageSize, setSchemaPageSize] = useState(10)
  const [allDicts, setAllDicts] = useState<DictSummary[]>([])
  const [error, setError] = useState('')
  const [fieldModal, setFieldModal] = useState(false)
  const [schemaModal, setSchemaModal] = useState(false)

  useEffect(() => {
    const t = setTimeout(() => {
      setDebouncedQ(q.trim())
      setDictPage(1)
    }, 200)
    return () => clearTimeout(t)
  }, [q])

  async function loadAll() {
    setError('')
    try {
      const [dl, fl, sl] = await Promise.all([
        api<PageResponse<DictSummary>>(
          `/workspaces/${workspaceId}/dictionaries?q=${encodeURIComponent(debouncedQ)}&page=${dictPage}&page_size=${dictPageSize}`,
        ),
        api<PageResponse<Record<string, unknown>>>(
          `/workspaces/${workspaceId}/fields?page=${fieldPage}&page_size=${fieldPageSize}`,
        ),
        api<PageResponse<Record<string, unknown>>>(
          `/workspaces/${workspaceId}/schemas?page=${schemaPage}&page_size=${schemaPageSize}`,
        ),
      ])
      setDicts(dl.items)
      setDictsTotal(dl.total)
      setFields(fl.items)
      setFieldsTotal(fl.total)
      setSchemas(sl.items)
      setSchemasTotal(sl.total)
    } catch (e) {
      setError((e as Error).message)
    }
  }

  useEffect(() => {
    setDictPage(1)
    setFieldPage(1)
    setSchemaPage(1)
  }, [workspaceId])

  useEffect(() => {
    loadAll()
  }, [workspaceId, debouncedQ, dictPage, dictPageSize, fieldPage, fieldPageSize, schemaPage, schemaPageSize])

  async function openFieldModal() {
    try {
      setAllDicts(await api<DictSummary[]>(`/workspaces/${workspaceId}/dictionaries`))
    } catch {
      setAllDicts(dicts)
    }
    setFieldModal(true)
  }

  async function openSchemaModal() {
    try {
      setAllFields(await api<Record<string, unknown>[]>(`/workspaces/${workspaceId}/fields`))
    } catch {
      setAllFields(fields)
    }
    setSchemaModal(true)
  }

  if (selectedId) {
    return (
      <DictionaryDetail
        workspaceId={workspaceId}
        dictId={selectedId}
        canManage={canManage}
        onBack={() => {
          setSelectedId(undefined)
          loadAll()
        }}
      />
    )
  }

  return (
    <div className="pageStack">
      <div className="pageHead">
        <div>
          <h1>数据字典与规范模板</h1>
          <p>统一管理业务编码、字段定义与数据集模板，发布后生成不可变快照。</p>
        </div>
        <div className="btnRow">
          {canManage && mode === 'dicts' && (
            <button className="primary" onClick={() => setCreateOpen(true)}>
              <Plus size={16} /> 新建字典
            </button>
          )}
          {canManage && mode === 'fields' && (
            <button className="primary" onClick={openFieldModal}>
              <Plus size={16} /> 新建字段
            </button>
          )}
          {canManage && mode === 'schemas' && (
            <button className="primary" onClick={openSchemaModal}>
              <Plus size={16} /> 新建模板
            </button>
          )}
        </div>
      </div>

      <nav className="tabs">
        <button className={mode === 'dicts' ? 'active' : ''} onClick={() => setMode('dicts')}>
          业务字典 <span>{dictsTotal}</span>
        </button>
        <button className={mode === 'fields' ? 'active' : ''} onClick={() => setMode('fields')}>
          字段定义 <span>{fieldsTotal}</span>
        </button>
        <button className={mode === 'schemas' ? 'active' : ''} onClick={() => setMode('schemas')}>
          数据集模板 <span>{schemasTotal}</span>
        </button>
      </nav>

      {error && <p className="error">{error}</p>}

      {mode === 'dicts' && (
        <>
          <div className="toolbar">
            <input
              aria-label="搜索字典"
              type="search"
              placeholder="搜索编码、名称或分类"
              value={q}
              onChange={(e) => setQ(e.target.value)}
            />
          </div>
          <section className="card">
            <div className="scroll">
              <table>
                <thead>
                  <tr>
                    <th>字典名称 / 编码</th>
                    <th>分类</th>
                    <th>结构</th>
                    <th>生效版本</th>
                    <th>工作草稿</th>
                    <th>引用字段</th>
                    <th>更新时间</th>
                  </tr>
                </thead>
                <tbody>
                  {dicts.map((d) => (
                    <tr key={d.id} className="clickable" onClick={() => setSelectedId(d.id)}>
                      <td>
                        <b>{d.name}</b>
                        <small>{d.code}</small>
                      </td>
                      <td>{d.category}</td>
                      <td>{d.structure === 'TREE' ? '树形' : '平铺'}</td>
                      <td>{d.published_version ? <span className="pill mint">v{d.published_version}</span> : '—'}</td>
                      <td>{d.draft_version ? <span className="pill amber">v{d.draft_version} 草稿</span> : '—'}</td>
                      <td>{d.ref_field_count}</td>
                      <td>{date(d.updated_at)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            {dicts.length ? (
              <Pagination
                page={dictPage}
                pageSize={dictPageSize}
                total={dictsTotal}
                unit="个字典"
                onChange={(nextPage, nextSize) => {
                  setDictPage(nextSize !== dictPageSize ? 1 : nextPage)
                  setDictPageSize(nextSize)
                }}
              />
            ) : (
              <div className="blank">暂无数据字典</div>
            )}
          </section>
        </>
      )}

      {mode === 'fields' && (
        <section className="card">
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>字段代码</th>
                  <th>中文名</th>
                  <th>类型</th>
                  <th>单位</th>
                  <th>必填</th>
                  <th>范围</th>
                  <th>关联字典</th>
                </tr>
              </thead>
              <tbody>
                {fields.map((f) => (
                  <tr key={String(f.id)}>
                    <td>
                      <code>{String(f.code)}</code>
                    </td>
                    <td>{String(f.name)}</td>
                    <td>{String(f.data_type)}</td>
                    <td>{String(f.unit || '—')}</td>
                    <td>{f.required ? '是' : '否'}</td>
                    <td>
                      {f.min_value != null || f.max_value != null
                        ? `${f.min_value ?? ''} ~ ${f.max_value ?? ''}`
                        : '—'}
                    </td>
                    <td>{f.dict_code ? `${f.dict_name} (${f.dict_code})` : '—'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {fields.length ? (
            <Pagination
              page={fieldPage}
              pageSize={fieldPageSize}
              total={fieldsTotal}
              unit="个字段"
              onChange={(nextPage, nextSize) => {
                setFieldPage(nextSize !== fieldPageSize ? 1 : nextPage)
                setFieldPageSize(nextSize)
              }}
            />
          ) : (
            <div className="blank">暂无字段定义</div>
          )}
        </section>
      )}

      {mode === 'schemas' && (
        <section className="card">
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>模板名称 / 编码</th>
                  <th>样本 ID 字段</th>
                  <th>媒体引用字段</th>
                  <th>生效版本</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {schemas.map((s) => (
                  <tr key={String(s.id)}>
                    <td>
                      <b>{String(s.name)}</b>
                      <small>{String(s.code)}</small>
                    </td>
                    <td>{String(s.sample_id_field || '—')}</td>
                    <td>{String(s.media_ref_field || '—')}</td>
                    <td>
                      {s.published_version ? (
                        <span className="pill mint">v{String(s.published_version)}</span>
                      ) : (
                        <span className="pill amber">草稿</span>
                      )}
                    </td>
                    <td>
                      {canManage && !!s.draft_version_id && (
                        <button
                          className="compactBtn primary"
                          onClick={async () => {
                            await api(`/workspaces/${workspaceId}/schemas/${s.id}/versions/${s.draft_version_id}/publish`, 'POST')
                            loadAll()
                          }}
                        >
                          发布模板
                        </button>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {schemas.length ? (
            <Pagination
              page={schemaPage}
              pageSize={schemaPageSize}
              total={schemasTotal}
              unit="个模板"
              onChange={(nextPage, nextSize) => {
                setSchemaPage(nextSize !== schemaPageSize ? 1 : nextPage)
                setSchemaPageSize(nextSize)
              }}
            />
          ) : (
            <div className="blank">暂无数据集模板</div>
          )}
        </section>
      )}

      {createOpen && (
        <CreateDictModal
          workspaceId={workspaceId}
          close={() => setCreateOpen(false)}
          created={(id) => {
            setCreateOpen(false)
            setSelectedId(id)
          }}
        />
      )}
      {fieldModal && (
        <CreateFieldModal
          workspaceId={workspaceId}
          dicts={allDicts.length ? allDicts : dicts}
          close={() => setFieldModal(false)}
          saved={() => {
            setFieldModal(false)
            loadAll()
          }}
        />
      )}
      {schemaModal && (
        <CreateSchemaModal
          workspaceId={workspaceId}
          fields={allFields.length ? allFields : fields}
          close={() => setSchemaModal(false)}
          saved={() => {
            setSchemaModal(false)
            loadAll()
          }}
        />
      )}
    </div>
  )
}

function DictionaryDetail({
  workspaceId,
  dictId,
  canManage,
  onBack,
}: {
  workspaceId: number
  dictId: number
  canManage: boolean
  onBack: () => void
}) {
  const [info, setInfo] = useState<{
    dictionary: DictSummary
    versions: { id: number; version: number; state: string; note: string; published_at?: string; item_count: number }[]
    referencing_fields: { id: number; code: string; name: string }[]
  }>()
  const [selectedVid, setSelectedVid] = useState<number>()
  const [impact, setImpact] = useState<Impact>()
  const [tab, setTab] = useState<'items' | 'fields' | 'impact' | 'versions'>('items')
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [publishOpen, setPublishOpen] = useState(false)
  const [publishNote, setPublishNote] = useState('')
  const [importOpen, setImportOpen] = useState(false)
  const [itemSearch, setItemSearch] = useState('')
  const filteredItems = (impact?.items || []).filter((item) => {
    const kw = itemSearch.trim().toLowerCase()
    if (!kw) return true
    return [item.code, item.label, item.aliases, item.parent_code].join(' ').toLowerCase().includes(kw)
  })
  const itemPager = useClientPagination(filteredItems, 15)
  const verPager = useClientPagination(info?.versions || [], 10)
  const fieldPager = useClientPagination(info?.referencing_fields || [], 10)

  async function load(vid?: number) {
    setError('')
    try {
      const detail = await api<typeof info>(`/workspaces/${workspaceId}/dictionaries/${dictId}`)
      if (!detail) return
      setInfo(detail)
      const target = vid || selectedVid || detail.versions[0]?.id
      if (target) {
        setSelectedVid(target)
        const imp = await api<Impact>(`/workspaces/${workspaceId}/dictionaries/${dictId}/versions/${target}/impact`)
        setImpact(imp)
      }
    } catch (e) {
      setError((e as Error).message)
    }
  }

  useEffect(() => {
    load()
  }, [workspaceId, dictId])

  if (!info || !impact) {
    return <div className="pageStack">{error ? <p className="error">{error}</p> : <p>读取中…</p>}</div>
  }

  const d = info.dictionary
  const curVer = info.versions.find((v) => v.id === selectedVid) || info.versions[0]
  const isDraft = curVer?.state === 'DRAFT'

  return (
    <div className="pageStack">
      <div className="pageHead">
        <div>
          <div>
            <button className="textLink" onClick={onBack}>
              ← 返回字典列表
            </button>
          </div>
          <div className="inline" style={{ marginTop: 6 }}>
            <h1>{d.name}</h1>
            <code className="slugTag">{d.code}</code>
            <span className={'pill ' + (isDraft ? 'amber' : 'mint')}>
              v{curVer.version} {isDraft ? '草稿' : '已发布'}
            </span>
          </div>
        </div>
        <div className="btnRow">
          <select
            aria-label="选择字典版本"
            value={curVer.id}
            onChange={(e) => load(Number(e.target.value))}
          >
            {info.versions.map((v) => (
              <option key={v.id} value={v.id}>
                v{v.version} · {v.state === 'DRAFT' ? '草稿' : '已发布'}
              </option>
            ))}
          </select>
          <a
            className="btnLink"
            href={`/api/v2/workspaces/${workspaceId}/dictionaries/${dictId}/versions/${curVer.id}/export`}
          >
            <Download size={16} /> 导出 CSV
          </a>
          {canManage && isDraft && (
            <>
              <button onClick={() => setImportOpen(true)}>
                <Upload size={16} /> 导入 CSV
              </button>
              <button className="primary" onClick={() => setPublishOpen(true)}>
                发布前检查
              </button>
            </>
          )}
          {canManage && !isDraft && !info.versions.some((v) => v.state === 'DRAFT') && (
            <button
              className="primary"
              onClick={async () => {
                const res = await api<{ id: number }>(
                  `/workspaces/${workspaceId}/dictionaries/${dictId}/versions`,
                  'POST',
                  { from_version: curVer.version },
                )
                setNotice(`已从 v${curVer.version} 派生新草稿`)
                load(res.id)
              }}
            >
              基于此版派生草稿
            </button>
          )}
        </div>
      </div>

      <nav className="tabs">
        <button className={tab === 'items' ? 'active' : ''} onClick={() => setTab('items')}>
          字典项
        </button>
        <button className={tab === 'fields' ? 'active' : ''} onClick={() => setTab('fields')}>
          字段绑定
        </button>
        <button className={tab === 'impact' ? 'active' : ''} onClick={() => setTab('impact')}>
          引用与影响
        </button>
        <button className={tab === 'versions' ? 'active' : ''} onClick={() => setTab('versions')}>
          版本记录
        </button>
      </nav>

      {error && <p className="error">{error}</p>}
      {notice && <p className="callout">{notice}</p>}

      {tab === 'items' && (
        <section className="card">
          <div className="cardHead">
            <input
              type="search"
              aria-label="筛选字典项"
              placeholder="搜索代码、显示名称或别名"
              value={itemSearch}
              onChange={(e) => {
                setItemSearch(e.target.value)
                itemPager.setPage(1)
              }}
              style={{ maxWidth: 280 }}
            />
            <span className="muted">共 {filteredItems.length} 项</span>
          </div>
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>代码</th>
                  <th>显示名称</th>
                  <th>上级</th>
                  <th>排序</th>
                  <th>状态</th>
                  <th>本版变更</th>
                </tr>
              </thead>
              <tbody>
                {itemPager.pageItems.map((item) => (
                  <tr key={item.code}>
                    <td>
                      <code>{item.code}</code>
                    </td>
                    <td>{item.label}</td>
                    <td>{item.parent_code || '—'}</td>
                    <td>{item.sort_order}</td>
                    <td>
                      <span className={'pill ' + (item.status === 'ACTIVE' ? 'mint' : 'amber')}>
                        {item.status === 'ACTIVE' ? '启用' : '停用'}
                      </span>
                    </td>
                    <td>{item.change || '沿用'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {filteredItems.length ? (
            <Pagination page={itemPager.page} pageSize={itemPager.pageSize} total={itemPager.total} unit="项" pageSizeOptions={[15, 30, 50]} onChange={itemPager.onPageChange} />
          ) : (
            <div className="blank">{impact.items.length ? '未找到匹配字典项' : '暂无字典项，可点击「导入 CSV」批量维护。'}</div>
          )}
        </section>
      )}

      {tab === 'fields' && (
        <section className="card">
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>字段代码</th>
                  <th>中文名</th>
                </tr>
              </thead>
              <tbody>
                {fieldPager.pageItems.map((f) => (
                  <tr key={f.id}>
                    <td>
                      <code>{f.code}</code>
                    </td>
                    <td>{f.name}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {info.referencing_fields.length ? (
            <Pagination page={fieldPager.page} pageSize={fieldPager.pageSize} total={fieldPager.total} unit="个字段" onChange={fieldPager.onPageChange} />
          ) : (
            <div className="blank">尚未绑定任何字段定义。</div>
          )}
        </section>
      )}

      {tab === 'impact' && (
        <section className="card pad">
          <div className="kpiStrip">
            <div>
              <small>涉及数据集</small>
              <b>{impact.affected_datasets}</b>
            </div>
            <div>
              <small>涉及版本</small>
              <b>{impact.affected_revisions}</b>
            </div>
            <div>
              <small>活跃上传任务</small>
              <b>{impact.active_upload_tasks}</b>
            </div>
            <div>
              <small>受停用代码影响记录</small>
              <b>{impact.affected_records}</b>
            </div>
          </div>
          {impact.newly_disabled_codes.length > 0 && (
            <p className="warning">
              本版停用代码：{impact.newly_disabled_codes.join('、')}。草稿升级前需处理对应记录。
            </p>
          )}
        </section>
      )}

      {tab === 'versions' && (
        <section className="card">
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>版本</th>
                  <th>状态</th>
                  <th>条目数</th>
                  <th>说明</th>
                  <th>发布时间</th>
                </tr>
              </thead>
              <tbody>
                {verPager.pageItems.map((v) => (
                  <tr key={v.id}>
                    <td>v{v.version}</td>
                    <td>
                      <span className={'pill ' + (v.state === 'PUBLISHED' ? 'mint' : 'amber')}>
                        {v.state === 'PUBLISHED' ? '已发布' : '草稿'}
                      </span>
                    </td>
                    <td>{v.item_count}</td>
                    <td>{v.note || '—'}</td>
                    <td>{date(v.published_at)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <Pagination page={verPager.page} pageSize={verPager.pageSize} total={verPager.total} unit="个版本" onChange={verPager.onPageChange} />
        </section>
      )}

      <div className="calloutRow">
        <b>影响分析</b>
        <span>
          {impact.base_version
            ? `已发布数据集继续使用 v${impact.base_version}。草稿升级前需处理 ${impact.affected_records} 条引用停用代码的记录。`
            : '首次发布后，新数据集草稿将固定引用该版本快照。'}
        </span>
        <button className="textLink" onClick={() => setTab('impact')}>
          查看明细
        </button>
      </div>

      {importOpen && (
        <ImportDictCsvModal
          workspaceId={workspaceId}
          dictId={dictId}
          versionId={curVer.id}
          close={() => setImportOpen(false)}
          saved={() => {
            setImportOpen(false)
            setNotice('字典 CSV 已批量导入草稿')
            load(curVer.id)
          }}
        />
      )}

      {publishOpen && (
        <Modal title={`发布前检查 · ${d.code} v${curVer.version}`} close={() => setPublishOpen(false)}>
          <p>
            本版共 {impact.items.length} 项；引用字段 {impact.referencing_fields.length} 个；受停用代码影响记录{' '}
            <b>{impact.affected_records}</b> 条。
          </p>
          <label>
            发布说明
            <textarea
              rows={3}
              value={publishNote}
              onChange={(e) => setPublishNote(e.target.value)}
              placeholder="描述本次新增、改名或停用原因"
            />
          </label>
          <footer>
            <button onClick={() => setPublishOpen(false)}>取消</button>
            <button
              className="primary"
              onClick={async () => {
                try {
                  await api(
                    `/workspaces/${workspaceId}/dictionaries/${dictId}/versions/${curVer.id}/publish`,
                    'POST',
                    { note: publishNote },
                  )
                  setPublishOpen(false)
                  setPublishNote('')
                  setNotice(`已正式发布 ${d.code} v${curVer.version}`)
                  load(curVer.id)
                } catch (e) {
                  setError((e as Error).message)
                  setPublishOpen(false)
                }
              }}
            >
              确认发布
            </button>
          </footer>
        </Modal>
      )}
    </div>
  )
}

function CreateDictModal({
  workspaceId,
  close,
  created,
}: {
  workspaceId: number
  close: () => void
  created: (id: number) => void
}) {
  const [code, setCode] = useState('')
  const [name, setName] = useState('')
  const [category, setCategory] = useState('业务')
  const [structure, setStructure] = useState('FLAT')
  const [error, setError] = useState('')

  async function save(e: FormEvent) {
    e.preventDefault()
    setError('')
    try {
      const res = await api<{ id: number }>(`/workspaces/${workspaceId}/dictionaries`, 'POST', {
        code,
        name,
        category,
        structure,
      })
      created(res.id)
    } catch (err) {
      setError((err as Error).message)
    }
  }

  return (
    <Modal title="新建数据字典" close={close}>
      <form onSubmit={save}>
        <div className="pair">
          <label>
            字典名称 *
            <input required value={name} onChange={(e) => setName(e.target.value)} placeholder="地表类型" />
          </label>
          <label>
            稳定编码 *
            <input required value={code} onChange={(e) => setCode(e.target.value)} placeholder="land_cover" />
          </label>
        </div>
        <div className="pair">
          <label>
            分类
            <input value={category} onChange={(e) => setCategory(e.target.value)} />
          </label>
          <label>
            结构
            <select value={structure} onChange={(e) => setStructure(e.target.value)}>
              <option value="FLAT">平铺</option>
              <option value="TREE">树形</option>
            </select>
          </label>
        </div>
        {error && <p className="error">{error}</p>}
        <footer>
          <button type="button" onClick={close}>
            取消
          </button>
          <button className="primary">创建草稿</button>
        </footer>
      </form>
    </Modal>
  )
}

function ImportDictCsvModal({
  workspaceId,
  dictId,
  versionId,
  close,
  saved,
}: {
  workspaceId: number
  dictId: number
  versionId: number
  close: () => void
  saved: () => void
}) {
  const [error, setError] = useState('')
  const [lineErrors, setLineErrors] = useState<{ line: number; field: string; message: string }[]>([])

  async function submit(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    setError('')
    setLineErrors([])
    try {
      await api(
        `/workspaces/${workspaceId}/dictionaries/${dictId}/versions/${versionId}/import`,
        'POST',
        new FormData(e.currentTarget),
      )
      saved()
    } catch (err: unknown) {
      const he = err as { message: string; details?: { errors?: { line: number; field: string; message: string }[] } }
      setError(he.message)
      if (he.details?.errors) setLineErrors(he.details.errors)
    }
  }

  return (
    <Modal title="批量导入字典 CSV" close={close}>
      <form onSubmit={submit}>
        <p>
          UTF-8 编码，表头需包含 <code>code,label,aliases,parent_code,sort_order,status,description</code>。冲突时整批拒绝。{' '}
          <a className="textLink" href={`/api/v2/workspaces/${workspaceId}/dictionaries/template`}>
            下载模板
          </a>
        </p>
        <input type="file" name="file" accept=".csv" required />
        {error && <p className="error">{error}</p>}
        {lineErrors.length > 0 && (
          <div className="scroll" style={{ maxHeight: 180 }}>
            <table>
              <thead>
                <tr>
                  <th>行号</th>
                  <th>字段</th>
                  <th>原因</th>
                </tr>
              </thead>
              <tbody>
                {lineErrors.map((le, i) => (
                  <tr key={i}>
                    <td>{le.line}</td>
                    <td>{le.field}</td>
                    <td>{le.message}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <footer>
          <button type="button" onClick={close}>
            取消
          </button>
          <button className="primary">上传并校验导入</button>
        </footer>
      </form>
    </Modal>
  )
}

function CreateFieldModal({
  workspaceId,
  dicts,
  close,
  saved,
}: {
  workspaceId: number
  dicts: DictSummary[]
  close: () => void
  saved: () => void
}) {
  const [code, setCode] = useState('')
  const [name, setName] = useState('')
  const [dataType, setDataType] = useState('string')
  const [unit, setUnit] = useState('')
  const [minVal, setMinVal] = useState('')
  const [maxVal, setMaxVal] = useState('')
  const [dictId, setDictId] = useState('')
  const [required, setRequired] = useState(false)
  const [error, setError] = useState('')

  async function submit(e: FormEvent) {
    e.preventDefault()
    setError('')
    try {
      await api(`/workspaces/${workspaceId}/fields`, 'POST', {
        code,
        name,
        data_type: dataType,
        unit,
        min_value: minVal || null,
        max_value: maxVal || null,
        dictionary_id: dictId ? Number(dictId) : null,
        required,
      })
      saved()
    } catch (err) {
      setError((err as Error).message)
    }
  }

  return (
    <Modal title="新建字段定义" close={close}>
      <form onSubmit={submit}>
        <div className="pair">
          <label>
            字段代码 *
            <input required value={code} onChange={(e) => setCode(e.target.value)} placeholder="category" />
          </label>
          <label>
            中文名 *
            <input required value={name} onChange={(e) => setName(e.target.value)} placeholder="地物类别" />
          </label>
        </div>
        <div className="pair">
          <label>
            类型
            <select value={dataType} onChange={(e) => setDataType(e.target.value)}>
              <option value="string">string</option>
              <option value="integer">integer</option>
              <option value="decimal">decimal</option>
              <option value="boolean">boolean</option>
              <option value="path">path</option>
              <option value="json">json</option>
            </select>
          </label>
          <label>
            单位
            <input value={unit} onChange={(e) => setUnit(e.target.value)} placeholder="m²" />
          </label>
        </div>
        <div className="pair">
          <label>
            最小值
            <input value={minVal} onChange={(e) => setMinVal(e.target.value)} />
          </label>
          <label>
            最大值
            <input value={maxVal} onChange={(e) => setMaxVal(e.target.value)} />
          </label>
        </div>
        <label>
          关联字典
          <select value={dictId} onChange={(e) => setDictId(e.target.value)}>
            <option value="">不关联</option>
            {dicts.map((d) => (
              <option key={d.id} value={d.id}>
                {d.name} ({d.code})
              </option>
            ))}
          </select>
        </label>
        <label className="checkLine">
          <input type="checkbox" checked={required} onChange={(e) => setRequired(e.target.checked)} />
          默认必填
        </label>
        {error && <p className="error">{error}</p>}
        <footer>
          <button type="button" onClick={close}>
            取消
          </button>
          <button className="primary">保存字段</button>
        </footer>
      </form>
    </Modal>
  )
}

function CreateSchemaModal({
  workspaceId,
  fields,
  close,
  saved,
}: {
  workspaceId: number
  fields: Record<string, unknown>[]
  close: () => void
  saved: () => void
}) {
  const [code, setCode] = useState('')
  const [name, setName] = useState('')
  const [sampleField, setSampleField] = useState('sample_id')
  const [mediaField, setMediaField] = useState('image_path')
  const [selected, setSelected] = useState<number[]>([])
  const [error, setError] = useState('')

  async function submit(e: FormEvent) {
    e.preventDefault()
    setError('')
    try {
      await api(`/workspaces/${workspaceId}/schemas`, 'POST', {
        code,
        name,
        sample_id_field: sampleField,
        media_ref_field: mediaField,
        fields: selected.map((fid) => ({ field_id: fid, required: false })),
      })
      saved()
    } catch (err) {
      setError((err as Error).message)
    }
  }

  return (
    <Modal title="新建数据集模板" close={close}>
      <form onSubmit={submit}>
        <div className="pair">
          <label>
            模板名称 *
            <input required value={name} onChange={(e) => setName(e.target.value)} placeholder="地表分类标注模板" />
          </label>
          <label>
            模板编码 *
            <input required value={code} onChange={(e) => setCode(e.target.value)} placeholder="land-cover-tpl" />
          </label>
        </div>
        <div className="pair">
          <label>
            样本 ID 字段
            <input value={sampleField} onChange={(e) => setSampleField(e.target.value)} />
          </label>
          <label>
            媒体引用字段
            <input value={mediaField} onChange={(e) => setMediaField(e.target.value)} />
          </label>
        </div>
        <div className="fieldChecklist">
          <small>绑定字段：</small>
          {fields.map((f) => {
            const fid = Number(f.id)
            return (
              <label key={fid} className="checkLine">
                <input
                  type="checkbox"
                  checked={selected.includes(fid)}
                  onChange={(e) =>
                    setSelected(e.target.checked ? [...selected, fid] : selected.filter((x) => x !== fid))
                  }
                />
                {String(f.name)} (<code>{String(f.code)}</code>)
              </label>
            )
          })}
        </div>
        {error && <p className="error">{error}</p>}
        <footer>
          <button type="button" onClick={close}>
            取消
          </button>
          <button className="primary">创建模板</button>
        </footer>
      </form>
    </Modal>
  )
}
