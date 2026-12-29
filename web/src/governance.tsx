import { FormEvent, useEffect, useState } from 'react'
import { Database, Play, Sparkles } from 'lucide-react'
import {
  api,
  Card,
  date,
  datasetKindLabels,
  DictOptionsMap,
  GovernanceJob,
  GovernanceProvider,
  states,
} from './api'
import { Modal } from './shared'

export function GovernancePage({
  workspaceId,
  canEdit,
  onOpenDataset,
}: {
  workspaceId: number
  canEdit: boolean
  onOpenDataset: (datasetId: number, revId?: number) => void
}) {
  const [providers, setProviders] = useState<GovernanceProvider[]>([])
  const [jobs, setJobs] = useState<GovernanceJob[]>([])
  const [datasets, setDatasets] = useState<Card[]>([])
  const [options, setOptions] = useState<DictOptionsMap>({})
  const [createMode, setCreateMode] = useState<'DERIVED_DATASET' | 'MASTER_DATA' | null>(null)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [busyId, setBusyId] = useState('')

  async function loadAll() {
    setError('')
    try {
      const [p, j, d, o] = await Promise.all([
        api<GovernanceProvider[]>(`/workspaces/${workspaceId}/ai/governance/providers`),
        api<GovernanceJob[]>(`/workspaces/${workspaceId}/ai/governance/jobs`),
        api<Card[]>(`/workspaces/${workspaceId}/datasets`),
        api<DictOptionsMap>(`/workspaces/${workspaceId}/dictionaries/options`),
      ])
      setProviders(p)
      setJobs(j)
      setDatasets(d.filter((x) => !x.archived))
      setOptions(o)
    } catch (e) {
      setError((e as Error).message)
    }
  }

  useEffect(() => {
    loadAll()
  }, [workspaceId])

  async function runExisting(jobId: string) {
    setBusyId(jobId)
    setError('')
    setNotice('')
    try {
      const res = await api<GovernanceJob>(`/workspaces/${workspaceId}/ai/governance/jobs/${jobId}/run`, 'POST')
      setNotice(`任务 ${res.code} 状态：${states[res.state] || res.state}`)
      await loadAll()
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusyId('')
    }
  }

  function statePill(state: string) {
    const cls = state === 'SUCCEEDED' ? 'mint' : state === 'FAILED' ? 'rose' : state === 'QUEUED' || state === 'RUNNING' ? 'amber' : 'neutral'
    const label =
      state === 'SUCCEEDED' ? '已完成' : state === 'FAILED' ? '失败' : state === 'QUEUED' ? '排队中' : state === 'RUNNING' ? '执行中' : state === 'CANCELLED' ? '已取消' : '草稿'
    return <span className={`pill ${cls}`}>{label}</span>
  }

  return (
    <div className="pageStack">
      <div className="pageHead">
        <div>
          <h1>AI 数据治理与主数据中心</h1>
          <p>面向 AI for Science 科学智能数据底座：将多源数据集治理为新的派生数据集或主题主数据集，并自动保留血缘。</p>
        </div>
      </div>

      {error && <p className="error">{error}</p>}
      {notice && <p className="callout">{notice}</p>}

      <div className="govGrid">
        <div className="govCard">
          <h2><Sparkles size={18} /> 模式一：多源治理生成新数据集</h2>
          <p className="muted">
            将已有的 1 个或多个源数据集经过清洗、去重、对齐或外部 AI Agent 加工后，生成全新的派生数据集（<code>DERIVED</code>）并记录完整上游血缘。
          </p>
          {canEdit && (
            <div>
              <button className="primary" onClick={() => setCreateMode('DERIVED_DATASET')}>
                发起派生数据集治理
              </button>
            </div>
          )}
        </div>
        <div className="govCard">
          <h2><Database size={18} /> 模式二：构建主题主数据集</h2>
          <p className="muted">
            将多个相关数据集按实体主键（如受试者 <code>subject_id</code>、设备 <code>device_id</code>）融合去重，形成黄金主题主数据集（<code>MASTER_DATA</code>）。
          </p>
          {canEdit && (
            <div>
              <button className="primary" onClick={() => setCreateMode('MASTER_DATA')}>
                构建主题主数据集
              </button>
            </div>
          )}
        </div>
      </div>

      <section className="card">
        <div className="cardHead">
          <strong>治理任务记录（{jobs.length}）</strong>
        </div>
        {jobs.length ? (
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>任务编号 / 名称</th>
                  <th>模式 / 主题域</th>
                  <th>源数据集</th>
                  <th>目标数据集</th>
                  <th>状态</th>
                  <th>结果摘要</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {jobs.map((j) => (
                  <tr key={j.id}>
                    <td>
                      <b>{j.name}</b>
                      <small><code>{j.code}</code> · {j.provider_key}</small>
                    </td>
                    <td>
                      <span className={`kindBadge ${j.job_type === 'MASTER_DATA' ? 'MASTER_DATA' : 'DERIVED'}`}>
                        {datasetKindLabels[j.job_type === 'MASTER_DATA' ? 'MASTER_DATA' : 'DERIVED']}
                      </span>
                      {j.master_domain && <small>主题域: {j.master_domain} / {j.entity_key_field}</small>}
                    </td>
                    <td className="wrap">
                      {(j.source_inputs || []).map((s, idx) => (
                        <small key={idx}><code>{s.slug}</code> v{s.version_number}</small>
                      ))}
                    </td>
                    <td>
                      {j.target_dataset_id ? (
                        <button
                          className="textLink inline"
                          onClick={() => onOpenDataset(j.target_dataset_id!, j.target_revision_id || undefined)}
                        >
                          {j.target_slug || `#${j.target_dataset_id}`}
                        </button>
                      ) : '—'}
                    </td>
                    <td>{statePill(j.state)}</td>
                    <td>
                      {j.error_message ? (
                        <small style={{ color: '#991b1b' }}>{j.error_message}</small>
                      ) : j.result_summary && Object.keys(j.result_summary).length ? (
                        <small>
                          输出 {String(j.result_summary.output_rows ?? j.result_summary.entity_count ?? '—')} 行
                        </small>
                      ) : (
                        <small className="muted">待执行</small>
                      )}
                      <small>{date(j.created_at)}</small>
                    </td>
                    <td className="nowrap">
                      {canEdit && (j.state === 'DRAFT' || j.state === 'FAILED') ? (
                        <button className="compactBtn" disabled={busyId === j.id} onClick={() => runExisting(j.id)}>
                          <Play size={13} /> 立即执行
                        </button>
                      ) : (
                        <span className="muted">—</span>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ) : (
          <div className="blank">
            <b>暂无 AI 数据治理任务</b>
            <span>点击上方任一模式即可从现有数据集发起治理，并自动建立血缘关系。</span>
          </div>
        )}
      </section>

      <section className="card pad">
        <h2 style={{ marginBottom: 12 }}>已注册治理引擎扩展（SPI）</h2>
        <div className="scroll">
          <table>
            <thead>
              <tr><th>引擎标识</th><th>名称</th><th>支持模式</th><th>能力说明</th></tr>
            </thead>
            <tbody>
              {providers.map((p) => (
                <tr key={p.key}>
                  <td><code>{p.key}</code></td>
                  <td><b>{p.display_name}</b></td>
                  <td>{p.supported_job_types.join(' / ')}</td>
                  <td className="wrap">{p.description}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>

      {createMode && (
        <CreateGovernanceModal
          workspaceId={workspaceId}
          mode={createMode}
          datasets={datasets}
          providers={providers.filter((p) => p.supported_job_types.includes(createMode))}
          options={options}
          close={() => setCreateMode(null)}
          done={(job) => {
            setCreateMode(null)
            setNotice(`已创建并执行任务 ${job.code}（${states[job.state] || job.state}）`)
            loadAll()
          }}
        />
      )}
    </div>
  )
}

function CreateGovernanceModal({
  workspaceId,
  mode,
  datasets,
  providers,
  options,
  close,
  done,
}: {
  workspaceId: number
  mode: 'DERIVED_DATASET' | 'MASTER_DATA'
  datasets: Card[]
  providers: GovernanceProvider[]
  options: DictOptionsMap
  close: () => void
  done: (job: GovernanceJob) => void
}) {
  const isMaster = mode === 'MASTER_DATA'
  const domainOpts = options.master_domain || []
  const catOpts = options.ds_category || []
  const [name, setName] = useState('')
  const [desc, setDesc] = useState('')
  const [providerKey, setProviderKey] = useState(providers[0]?.key || (isMaster ? 'builtin_master_entity' : 'builtin_merge_clean'))
  const [selectedDs, setSelectedDs] = useState<number[]>([])
  const [masterDomain, setMasterDomain] = useState(domainOpts[0]?.code || 'subject')
  const [entityKeyField, setEntityKeyField] = useState('subject_id')
  const [dedupBy, setDedupBy] = useState('')
  const [conflictStrategy, setConflictStrategy] = useState('latest_non_null')
  const [targetCategory, setTargetCategory] = useState(isMaster ? '主题主数据' : catOpts[0]?.code || '实验记录')
  const [autoRun, setAutoRun] = useState(true)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  function toggleDs(did: number) {
    setSelectedDs((prev) => (prev.includes(did) ? prev.filter((x) => x !== did) : [...prev, did]))
  }

  async function submit(e: FormEvent) {
    e.preventDefault()
    if (!selectedDs.length) {
      setError('请至少选择一个源数据集')
      return
    }
    setBusy(true)
    setError('')
    try {
      const res = await api<GovernanceJob>(`/workspaces/${workspaceId}/ai/governance/jobs`, 'POST', {
        job_type: mode,
        name,
        description: desc,
        provider_key: providerKey,
        source_inputs: selectedDs.map((dataset_id) => ({ dataset_id })),
        master_domain: isMaster ? masterDomain : '',
        entity_key_field: isMaster ? entityKeyField : '',
        target_title: name,
        target_category: targetCategory,
        pipeline_spec: isMaster ? { conflict_strategy: conflictStrategy } : { dedup_by: dedupBy, drop_empty_rows: true },
        auto_run: autoRun,
      })
      done(res)
    } catch (err) {
      setError((err as Error).message)
      setBusy(false)
    }
  }

  return (
    <Modal title={isMaster ? '构建主题主数据集' : '发起派生数据集治理'} close={close} wide>
      <form onSubmit={submit}>
        <div className="pair">
          <label>
            治理任务 / 目标数据集名称 *
            <input required value={name} onChange={(e) => setName(e.target.value)} placeholder={isMaster ? '例如 受试者主数据集' : '例如 多源融合观测集'} />
          </label>
          <label>
            治理引擎（SPI）
            <select value={providerKey} onChange={(e) => setProviderKey(e.target.value)}>
              {providers.map((p) => (
                <option key={p.key} value={p.key}>
                  {p.display_name} ({p.key})
                </option>
              ))}
            </select>
          </label>
        </div>

        <div className="pair">
          <label>
            目标数据分类（字典维护）
            <select value={targetCategory} onChange={(e) => setTargetCategory(e.target.value)}>
              {catOpts.map((o) => (
                <option key={o.code} value={o.code}>{o.label}</option>
              ))}
            </select>
          </label>
          {isMaster ? (
            <label>
              主数据主题域（字典维护）
              <select
                value={masterDomain}
                onChange={(e) => {
                  const dom = e.target.value
                  setMasterDomain(dom)
                  if (dom === 'device') setEntityKeyField('device_id')
                  else if (dom === 'subject') setEntityKeyField('subject_id')
                  else if (dom === 'specimen') setEntityKeyField('specimen_id')
                  else setEntityKeyField(`${dom}_id`)
                }}
              >
                {domainOpts.map((o) => (
                  <option key={o.code} value={o.code}>{o.label} ({o.code})</option>
                ))}
              </select>
            </label>
          ) : (
            <label>
              去重键字段（可选）
              <input value={dedupBy} onChange={(e) => setDedupBy(e.target.value)} placeholder="如 sample_id" />
            </label>
          )}
        </div>

        {isMaster && (
          <div className="pair">
            <label>
              实体主键字段 *
              <input required value={entityKeyField} onChange={(e) => setEntityKeyField(e.target.value)} placeholder="如 subject_id 或 device_id" />
            </label>
            <label>
              冲突字段融合策略
              <select value={conflictStrategy} onChange={(e) => setConflictStrategy(e.target.value)}>
                <option value="latest_non_null">后入非空优先（latest_non_null）</option>
                <option value="first_non_null">先入非空优先（first_non_null）</option>
              </select>
            </label>
          </div>
        )}

        <label>
          选择源数据集（可多选，已选 {selectedDs.length} 项）
          <div className="fieldChecklist">
            {datasets.map((d) => (
              <label key={d.dataset_id} className="checkLine">
                <input
                  type="checkbox"
                  checked={selectedDs.includes(d.dataset_id)}
                  onChange={() => toggleDs(d.dataset_id)}
                />
                <span>
                  <b>{d.title}</b> <code>{d.slug}</code> · {d.rows} 行
                </span>
              </label>
            ))}
            {!datasets.length && <span className="muted">当前工作区暂无可用源数据集</span>}
          </div>
        </label>

        <label>
          治理说明
          <textarea rows={2} value={desc} onChange={(e) => setDesc(e.target.value)} placeholder="说明清洗规则、对齐目标或 AI Prompt 指令" />
        </label>

        <label className="checkLine">
          <input type="checkbox" checked={autoRun} onChange={(e) => setAutoRun(e.target.checked)} />
          创建后立即执行并生成目标数据集草稿与血缘关系
        </label>

        {error && <p className="error">{error}</p>}
        <footer>
          <button type="button" onClick={close}>取消</button>
          <button className="primary" disabled={busy}>{busy ? '处理中…' : '创建治理任务'}</button>
        </footer>
      </form>
    </Modal>
  )
}
