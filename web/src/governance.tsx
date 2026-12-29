import { FormEvent, useEffect, useState } from 'react'
import {
  Copy,
  Cpu,
  Database,
  Eye,
  Pencil,
  Play,
  RotateCcw,
  Sparkles,
  Trash2,
  XCircle,
} from 'lucide-react'
import {
  api,
  date,
  datasetKindLabels,
  DictOptionsMap,
  GovernanceJob,
  GovernanceProvider,
  GovernanceSkill,
  LlmStatus,
  LlmTestResult,
  MasterDataModel,
  modalityLabels,
  PageResponse,
  states,
} from './api'
import { DatasetPicker } from './datasetPicker'
import { EtlStudio } from './etlStudio'
import { MasterModelsPanel } from './masterModels'
import { GovernanceSkillsPanel } from './governanceSkills'
import { Modal, Pagination } from './shared'

export function GovernancePage({
  workspaceId,
  canEdit,
  onOpenDataset,
}: {
  workspaceId: number
  canEdit: boolean
  onOpenDataset: (datasetId: number, revId?: number) => void
}) {
  const [subTab, setSubTab] = useState<'studio' | 'jobs' | 'models' | 'skills' | 'llm'>('studio')
  const [studioPresetSkill, setStudioPresetSkill] = useState<GovernanceSkill | null>(null)
  const [providers, setProviders] = useState<GovernanceProvider[]>([])
  const [jobs, setJobs] = useState<GovernanceJob[]>([])
  const [jobsTotal, setJobsTotal] = useState(0)
  const [jobPage, setJobPage] = useState(1)
  const [jobPageSize, setJobPageSize] = useState(10)
  const [options, setOptions] = useState<DictOptionsMap>({})
  const [models, setModels] = useState<MasterDataModel[]>([])
  const [modelsTotal, setModelsTotal] = useState(0)
  const [skills, setSkills] = useState<GovernanceSkill[]>([])
  const [skillsTotal, setSkillsTotal] = useState(0)
  const [dsRefreshKey, setDsRefreshKey] = useState(0)
  const [llmStatus, setLlmStatus] = useState<LlmStatus | null>(null)
  const [llmTest, setLlmTest] = useState<LlmTestResult | null>(null)
  const [testingLlm, setTestingLlm] = useState(false)

  // Task Maintenance filters & modals
  const [jobSearch, setJobSearch] = useState('')
  const [jobTypeFilter, setJobTypeFilter] = useState('')
  const [jobStateFilter, setJobStateFilter] = useState('')
  const [jobModal, setJobModal] = useState<{
    mode: 'DERIVED_DATASET' | 'MASTER_DATA'
    editing?: GovernanceJob
    presetSkill?: GovernanceSkill
  } | null>(null)
  const [detailJob, setDetailJob] = useState<GovernanceJob | null>(null)

  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [busyId, setBusyId] = useState('')

  async function loadJobs(overridePage?: number, overrideSize?: number) {
    const jq = new URLSearchParams({
      job_type: jobTypeFilter,
      state: jobStateFilter,
      q: jobSearch,
      page: String(overridePage ?? jobPage),
      page_size: String(overrideSize ?? jobPageSize),
    })
    const res = await api<PageResponse<GovernanceJob>>(`/workspaces/${workspaceId}/ai/governance/jobs?${jq}`)
    setJobs(res.items)
    setJobsTotal(res.total)
    if (res.page !== (overridePage ?? jobPage)) setJobPage(res.page)
  }

  async function loadAll() {
    setError('')
    try {
      const [p, o, m, s, ls] = await Promise.all([
        api<GovernanceProvider[]>(`/workspaces/${workspaceId}/ai/governance/providers`),
        api<DictOptionsMap>(`/workspaces/${workspaceId}/dictionaries/options`),
        api<MasterDataModel[]>(`/workspaces/${workspaceId}/ai/master-models`),
        api<GovernanceSkill[]>(`/workspaces/${workspaceId}/ai/skills`),
        api<LlmStatus>(`/workspaces/${workspaceId}/ai/llm/status`),
        loadJobs(),
      ])
      setProviders(p)
      setOptions(o)
      setModels(m)
      setModelsTotal(m.length)
      setSkills(s)
      setSkillsTotal(s.length)
      setLlmStatus(ls)
      setDsRefreshKey((n) => n + 1)
    } catch (e) {
      setError((e as Error).message)
    }
  }

  useEffect(() => {
    setJobPage(1)
    loadAll()
  }, [workspaceId])

  useEffect(() => {
    loadJobs().catch((e) => setError((e as Error).message))
  }, [jobTypeFilter, jobStateFilter, jobPage, jobPageSize])

  async function runJob(jobId: string) {
    setBusyId(jobId)
    setError('')
    setNotice('')
    try {
      const res = await api<GovernanceJob>(`/workspaces/${workspaceId}/ai/governance/jobs/${jobId}/run`, 'POST')
      setNotice(`任务 ${res.code} 执行完成，状态：${states[res.state] || res.state}`)
      await loadAll()
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusyId('')
    }
  }

  async function cloneJob(job: GovernanceJob) {
    setBusyId(job.id)
    setError('')
    setNotice('')
    try {
      const res = await api<GovernanceJob>(`/workspaces/${workspaceId}/ai/governance/jobs/${job.id}/clone`, 'POST', {})
      setNotice(`已复制生成新草稿任务 ${res.code}（${res.name}）`)
      await loadAll()
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusyId('')
    }
  }

  async function cancelJob(job: GovernanceJob) {
    if (!confirm(`确认取消任务 ${job.code}（${job.name}）？`)) return
    setBusyId(job.id)
    setError('')
    try {
      await api(`/workspaces/${workspaceId}/ai/governance/jobs/${job.id}/cancel`, 'POST')
      setNotice(`已取消任务 ${job.code}`)
      await loadAll()
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusyId('')
    }
  }

  async function deleteJob(job: GovernanceJob) {
    if (!confirm(`确认删除任务 ${job.code}（${job.name}）？删除后任务记录不可恢复。`)) return
    setBusyId(job.id)
    setError('')
    try {
      await api(`/workspaces/${workspaceId}/ai/governance/jobs/${job.id}`, 'DELETE')
      setNotice(`已删除任务 ${job.code}`)
      await loadAll()
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusyId('')
    }
  }

  async function distillSkill(job: GovernanceJob) {
    setBusyId(job.id)
    setError('')
    setNotice('')
    try {
      const res = await api<GovernanceSkill>(`/workspaces/${workspaceId}/ai/governance/jobs/${job.id}/distill-skill`, 'POST', {
        publish_now: false,
      })
      setNotice(`已从任务 ${job.code} 沉淀治理技能「${res.name}」（${res.code}），请在「治理技能库 (SKILL)」维护发布。`)
      await loadAll()
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusyId('')
    }
  }

  async function runLlmTest() {
    setTestingLlm(true)
    setError('')
    try {
      const res = await api<LlmTestResult>(`/workspaces/${workspaceId}/ai/llm/test`, 'POST')
      setLlmTest(res)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setTestingLlm(false)
    }
  }

  function statePill(state: string) {
    const cls = state === 'SUCCEEDED' ? 'mint' : state === 'FAILED' ? 'rose' : state === 'QUEUED' || state === 'RUNNING' ? 'amber' : 'neutral'
    return <span className={`pill ${cls}`}>{states[state] || state}</span>
  }

  return (
    <div className="pageStack">
      <div className="pageHead">
        <div>
          <h1>AI 数据治理与主数据中心</h1>
          <p>面向 AI for Science 科学智能数据底座：支持双模式 AI 治理任务维护、主数据规范建模与版本管理、可共享 SKILL 技能库及大模型智能体引擎。</p>
        </div>
        {llmStatus && (
          <div className="inline">
            <span className={`pill ${llmStatus.configured ? 'mint' : 'amber'}`}>
              <Cpu size={13} /> {llmStatus.configured ? `LLM 已配置 · ${llmStatus.model}` : 'LLM 未配置'}
            </span>
          </div>
        )}
      </div>

      <nav className="tabs govSubTabs">
        <button className={subTab === 'studio' ? 'active' : ''} onClick={() => setSubTab('studio')}>
          AI 加工工作台 (ETL)
        </button>
        <button className={subTab === 'jobs' ? 'active' : ''} onClick={() => setSubTab('jobs')}>
          治理任务维护 <span>{jobsTotal}</span>
        </button>
        <button className={subTab === 'models' ? 'active' : ''} onClick={() => setSubTab('models')}>
          主数据建模 (MDM) <span>{modelsTotal}</span>
        </button>
        <button className={subTab === 'skills' ? 'active' : ''} onClick={() => setSubTab('skills')}>
          治理技能库 (SKILL) <span>{skillsTotal}</span>
        </button>
        <button className={subTab === 'llm' ? 'active' : ''} onClick={() => setSubTab('llm')}>
          大模型与引擎
        </button>
      </nav>

      {error && <p className="error">{error}</p>}
      {notice && <p className="callout">{notice}</p>}

      {subTab === 'studio' && (
        <EtlStudio
          workspaceId={workspaceId}
          canEdit={canEdit}
          models={models}
          skills={skills}
          options={options}
          llmConfigured={!!llmStatus?.configured}
          refreshKey={dsRefreshKey}
          presetSkill={studioPresetSkill}
          onClearPreset={() => setStudioPresetSkill(null)}
          onJobCompleted={() => { loadAll() }}
          onOpenDataset={onOpenDataset}
        />
      )}

      {subTab === 'jobs' && (
        <div className="pageStack">
          <div className="govGrid">
            <div className="govCard">
              <h2><Sparkles size={18} /> 模式一：多源治理生成新数据集</h2>
              <p className="muted">
                将 1..N 个源数据集经过 AI 语义对齐、去重清洗或 SKILL 流程加工后，生成全新派生数据集（<code>DERIVED</code>）并记录完整上下游血缘。
              </p>
              {canEdit && (
                <div>
                  <button className="primary" onClick={() => setJobModal({ mode: 'DERIVED_DATASET' })}>
                    发起派生数据集治理
                  </button>
                </div>
              )}
            </div>
            <div className="govCard">
              <h2><Database size={18} /> 模式二：按主数据规范构建主题主数据集</h2>
              <p className="muted">
                绑定已发布的<strong>主数据模型版本</strong>（如受试者/设备主数据模型），经 AI 治理智能体完成同义词映射、主键归一化与冲突消解，输出黄金主数据集（<code>MASTER_DATA</code>）。
              </p>
              {canEdit && (
                <div className="inline">
                  <button className="primary" onClick={() => setJobModal({ mode: 'MASTER_DATA' })}>
                    构建主题主数据集
                  </button>
                  <button onClick={() => setSubTab('models')}>管理主数据模型</button>
                </div>
              )}
            </div>
          </div>

          <div className="toolbar">
            <div className="searchBox">
              <input
                aria-label="搜索治理任务"
                type="search"
                placeholder="搜索任务编号、名称或说明"
                value={jobSearch}
                onChange={(e) => setJobSearch(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter') loadAll()
                }}
              />
            </div>
            <select
              aria-label="治理模式筛选"
              value={jobTypeFilter}
              onChange={(e) => {
                setJobTypeFilter(e.target.value)
                setJobPage(1)
              }}
            >
              <option value="">全部治理模式</option>
              <option value="DERIVED_DATASET">模式一：派生数据集</option>
              <option value="MASTER_DATA">模式二：主题主数据集</option>
            </select>
            <select
              aria-label="任务状态筛选"
              value={jobStateFilter}
              onChange={(e) => {
                setJobStateFilter(e.target.value)
                setJobPage(1)
              }}
            >
              <option value="">全部状态</option>
              <option value="DRAFT">草稿</option>
              <option value="QUEUED">排队中</option>
              <option value="RUNNING">执行中</option>
              <option value="SUCCEEDED">已完成</option>
              <option value="FAILED">失败</option>
              <option value="CANCELLED">已取消</option>
            </select>
            <button onClick={() => { setJobPage(1); loadJobs(1).catch((e) => setError((e as Error).message)) }}>查询</button>
          </div>

          <section className="card">
            <div className="cardHead">
              <strong>治理任务维护列表（{jobsTotal}）</strong>
              <small className="muted">支持查看 AI 执行轨迹、编辑重跑、复制任务、沉淀为可共享 SKILL 与删除草稿。</small>
            </div>
            {jobs.length ? (
              <>
                <div className="scroll">
                  <table>
                  <thead>
                    <tr>
                      <th>任务编号 / 名称</th>
                      <th>模式 / 主数据模型</th>
                      <th>引擎 / SKILL</th>
                      <th>源 → 目标数据集</th>
                      <th>状态</th>
                      <th>结果摘要</th>
                      <th>操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    {jobs.map((j) => {
                      const canModify = canEdit && ['DRAFT', 'FAILED', 'CANCELLED'].includes(j.state)
                      const canRerun = canEdit && (j.state === 'DRAFT' || j.state === 'FAILED' || (j.state === 'SUCCEEDED' && j.target_state === 'DRAFT'))
                      const canCancel = canEdit && ['DRAFT', 'QUEUED', 'FAILED'].includes(j.state)
                      return (
                        <tr key={j.id}>
                          <td>
                            <b>{j.name}</b>
                            <small><code>{j.code}</code> · 第 {j.run_count || 0} 次执行</small>
                          </td>
                          <td>
                            <span className={`kindBadge ${j.job_type === 'MASTER_DATA' ? 'MASTER_DATA' : 'DERIVED'}`} style={{ marginLeft: 0 }}>
                              {datasetKindLabels[j.job_type === 'MASTER_DATA' ? 'MASTER_DATA' : 'DERIVED']}
                            </span>
                            {j.master_model_code ? (
                              <small>{j.master_model_code}@v{j.master_model_version}</small>
                            ) : j.master_domain ? (
                              <small>{j.master_domain} / {j.entity_key_field}</small>
                            ) : null}
                            {(j.source_modalities || []).length > 0 && (
                              <div className="tagChipRow" style={{ marginTop: 3 }}>
                                {(j.source_modalities || []).map((m) => (
                                  <span key={m} className={`modalityBadge mod-${m}`}>{modalityLabels[m] || m}</span>
                                ))}
                              </div>
                            )}
                          </td>
                          <td>
                            <small><code>{j.provider_key}</code></small>
                            {j.skill_name && <small>SKILL: {j.skill_name}</small>}
                          </td>
                          <td className="wrap">
                            <small>{(j.source_inputs || []).length} 个源 →{' '}
                              {j.target_dataset_id ? (
                                <button
                                  className="textLink inline"
                                  onClick={() => onOpenDataset(j.target_dataset_id!, j.target_revision_id || undefined)}
                                >
                                  {j.target_slug || `#${j.target_dataset_id}`}
                                </button>
                              ) : '—'}
                            </small>
                          </td>
                          <td>{statePill(j.state)}</td>
                          <td>
                            {j.error_message ? (
                              <small style={{ color: '#991b1b' }}>{j.error_message.slice(0, 48)}</small>
                            ) : j.result_summary && Object.keys(j.result_summary).length ? (
                              <small>
                                输出 {String(j.result_summary.output_rows ?? j.result_summary.entity_count ?? '—')} 行
                                {j.quality_score != null ? ` · 质量 ${j.quality_score}` : ''}
                                {j.result_summary.llm_used ? ' · LLM' : ''}
                              </small>
                            ) : (
                              <small className="muted">待执行</small>
                            )}
                            <small>{date(j.created_at)}</small>
                          </td>
                          <td className="nowrap">
                            <div className="inline" style={{ gap: 4 }}>
                              <button className="compactBtn" title="任务详情与执行轨迹" onClick={() => setDetailJob(j)}>
                                <Eye size={13} /> 详情
                              </button>
                              {canModify && (
                                <button className="compactBtn" title="编辑任务" onClick={() => setJobModal({ mode: j.job_type, editing: j })}>
                                  <Pencil size={13} /> 编辑
                                </button>
                              )}
                              {canRerun && (
                                <button className="compactBtn" disabled={busyId === j.id} onClick={() => runJob(j.id)}>
                                  {j.state === 'SUCCEEDED' ? <RotateCcw size={13} /> : <Play size={13} />}
                                  {j.state === 'SUCCEEDED' ? '重跑' : '执行'}
                                </button>
                              )}
                              {canEdit && (
                                <button className="compactBtn" title="复制任务" disabled={busyId === j.id} onClick={() => cloneJob(j)}>
                                  <Copy size={13} /> 复制
                                </button>
                              )}
                              {canEdit && j.state === 'SUCCEEDED' && (
                                <button className="compactBtn" title="沉淀为治理 SKILL" disabled={busyId === j.id} onClick={() => distillSkill(j)}>
                                  <Sparkles size={13} /> 沉淀SKILL
                                </button>
                              )}
                              {canCancel && (
                                <button className="icon" title="取消任务" aria-label="取消任务" disabled={busyId === j.id} onClick={() => cancelJob(j)}>
                                  <XCircle size={15} />
                                </button>
                              )}
                              {canModify && (
                                <button className="icon" title="删除任务" aria-label="删除任务" disabled={busyId === j.id} onClick={() => deleteJob(j)}>
                                  <Trash2 size={15} />
                                </button>
                              )}
                            </div>
                          </td>
                        </tr>
                      )
                    })}
                  </tbody>
                </table>
                </div>
                <Pagination
                  page={jobPage}
                  pageSize={jobPageSize}
                  total={jobsTotal}
                  unit="条任务"
                  onChange={(nextPage, nextSize) => {
                    setJobPage(nextSize !== jobPageSize ? 1 : nextPage)
                    setJobPageSize(nextSize)
                  }}
                />
              </>
            ) : (
              <div className="blank">
                <b>暂无 AI 数据治理任务</b>
                <span>点击上方任一模式创建治理任务，或在「治理技能库 (SKILL)」中一键复用已有流程。</span>
              </div>
            )}
          </section>
        </div>
      )}

      {subTab === 'models' && (
        <MasterModelsPanel
          workspaceId={workspaceId}
          canEdit={canEdit}
          options={options}
          onOpenDataset={onOpenDataset}
          onTotalChange={setModelsTotal}
        />
      )}

      {subTab === 'skills' && (
        <GovernanceSkillsPanel
          workspaceId={workspaceId}
          canEdit={canEdit}
          providers={providers}
          onTotalChange={setSkillsTotal}
          onUseSkill={(skill) => {
            if (skill.etl_steps_template && skill.etl_steps_template.length > 0) {
              setStudioPresetSkill(skill)
              setSubTab('studio')
            } else {
              const targetMode: 'DERIVED_DATASET' | 'MASTER_DATA' =
                skill.applicable_mode === 'MASTER_DATA' ? 'MASTER_DATA' : 'DERIVED_DATASET'
              setSubTab('jobs')
              setJobModal({ mode: targetMode, presetSkill: skill })
            }
          }}
        />
      )}

      {subTab === 'llm' && (
        <div className="pageStack">
          <section className="card pad">
            <div className="introSectionHead">
              <h2><Cpu size={17} /> 大模型配置与连通性检测</h2>
              <button className="primary compactBtn" disabled={testingLlm} onClick={runLlmTest}>
                {testingLlm ? '检测中…' : '测试大模型连通性'}
              </button>
            </div>
            {llmStatus ? (
              <div className="llmStatusGrid">
                <div><small>配置状态</small><b>{llmStatus.configured ? '已配置（可用）' : '未配置'}</b></div>
                <div><small>Base URL</small><code className="mono">{llmStatus.base_url || '—'}</code></div>
                <div><small>目标模型</small><code>{llmStatus.model}</code></div>
                <div><small>API Key（脱敏）</small><code>{llmStatus.api_key_masked || '—'}</code></div>
                <div><small>超时阈值</small><b>{llmStatus.timeout_sec}s</b></div>
              </div>
            ) : (
              <p className="muted">读取配置中…</p>
            )}
            {llmTest && (
              <p className={llmTest.ok ? 'callout' : 'error'} style={{ marginTop: 14 }}>
                {llmTest.ok
                  ? `连通成功！实际响应模型：${llmTest.resolved_model}，延迟 ${llmTest.latency_ms} ms，回复预览：「${llmTest.reply_preview}」`
                  : `连通失败：${llmTest.error}`}
              </p>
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

          <section className="card pad">
            <h2 style={{ marginBottom: 10 }}>AI for Science 科学数据底座能力成熟度（V2.3）</h2>
            <div className="scroll">
              <table>
                <thead><tr><th>核心维度</th><th>当前状态</th><th>后续演进重点</th></tr></thead>
                <tbody>
                  <tr><td>AI 辅助零代码多模态 ETL</td><td><span className="pill mint">V2.3 上线</span></td><td>扩充 HDF5 / NetCDF / Parquet / DICOM 等科研格式原生解析与分布式执行</td></tr>
                  <tr><td>隐私安全与质量评分门禁</td><td><span className="pill mint">V2.3 上线</span></td><td>增加自定义脱敏词库、下载水印与 DUA 在线审批</td></tr>
                  <tr><td>AI 语义理解与探索</td><td><span className="pill mint">已增强</span></td><td>增加向量/语义检索与原生 MCP Server，供外部科研 Agent 零代码发现数据</td></tr>
                  <tr><td>AI 智能文档生成</td><td><span className="pill mint">V2.2 上线</span></td><td>支持多模态样本视觉摘要与引用文献自动关联核验</td></tr>
                  <tr><td>主数据建模与治理 (MDM)</td><td><span className="pill mint">V2.2 上线</span></td><td>支持跨工作区主数据发布订阅、模糊相似度匹配与自动变更告警</td></tr>
                  <tr><td>治理 SKILL 共享沉淀</td><td><span className="pill mint">V2.3 增强</span></td><td>支持 SKILL 在线导入/版本差异对比及评测基准评分</td></tr>
                  <tr><td>科研 FAIR 合规出版</td><td><span className="pill amber">待补齐</span></td><td>DOI/CSTR 持久化标识、RO-Crate 导出与物理量单位一致性校验</td></tr>
                </tbody>
              </table>
            </div>
          </section>
        </div>
      )}

      {jobModal && (
        <GovernanceJobModal
          workspaceId={workspaceId}
          mode={jobModal.mode}
          editing={jobModal.editing}
          presetSkill={jobModal.presetSkill}
          providers={providers.filter((p) => p.supported_job_types.includes(jobModal.mode))}
          models={models.filter((m) => !!m.published_version_id)}
          skills={skills.filter((s) => s.state === 'PUBLISHED' && (s.applicable_mode === 'BOTH' || s.applicable_mode === jobModal.mode))}
          options={options}
          llmConfigured={!!llmStatus?.configured}
          close={() => setJobModal(null)}
          done={(job, isEdit) => {
            setJobModal(null)
            setNotice(
              isEdit
                ? `已更新治理任务 ${job.code}`
                : `已创建任务 ${job.code}（${states[job.state] || job.state}）`,
            )
            loadAll()
          }}
        />
      )}

      {detailJob && (
        <JobDetailModal
          job={detailJob}
          onOpenDataset={onOpenDataset}
          onClose={() => setDetailJob(null)}
        />
      )}
    </div>
  )
}

function JobDetailModal({
  job,
  onOpenDataset,
  onClose,
}: {
  job: GovernanceJob
  onOpenDataset: (did: number, rid?: number) => void
  onClose: () => void
}) {
  const rs = job.result_summary || {}
  const qr = job.quality_report || {}
  const stepMetrics = qr.step_metrics || []
  const colMap = (rs.column_mappings as Record<string, string>) || {}
  const conformance = (rs.mdm_conformance as { attribute: string; required: boolean; non_null: number; null_rate: number; status: string }[]) || qr.quality_gate?.mdm_conformance || []
  const logs = job.execution_log || []

  return (
    <Modal title={`治理任务详情 · ${job.code}`} close={onClose} wide>
      <div className="inline" style={{ marginBottom: 12 }}>
        <b>{job.name}</b>
        <span className={`pill ${job.state === 'SUCCEEDED' ? 'mint' : job.state === 'FAILED' ? 'rose' : 'amber'}`}>
          {states[job.state] || job.state}
        </span>
        <span className={`kindBadge ${job.job_type === 'MASTER_DATA' ? 'MASTER_DATA' : 'DERIVED'}`} style={{ marginLeft: 0 }}>
          {datasetKindLabels[job.job_type === 'MASTER_DATA' ? 'MASTER_DATA' : 'DERIVED']}
        </span>
        {job.master_model_code && <span className="metaPill cat">{job.master_model_code}@v{job.master_model_version}</span>}
        {job.skill_name && <span className="metaPill">SKILL: {job.skill_name}</span>}
      </div>

      {job.description && <p className="muted" style={{ marginBottom: 10 }}>{job.description}</p>}
      {job.ai_prompt && (
        <div className="callout" style={{ marginBottom: 12 }}>
          <strong>AI 治理指令：</strong>{job.ai_prompt}
        </div>
      )}
      {rs.plan_summary ? (
        <div className="callout" style={{ marginBottom: 12 }}>
          <strong>AI 规划方案：</strong>{String(rs.plan_summary)}
          {rs.model ? <small>执行模型：{String(rs.model)}</small> : null}
        </div>
      ) : null}

      <div className="pair" style={{ marginBottom: 14 }}>
        <div className="card pad">
          <small>源数据集（{(job.source_inputs || []).length}）</small>
          {(job.source_inputs || []).map((s, i) => (
            <div key={i} style={{ marginTop: 4 }}>
              <code>{s.slug}</code> v{s.version_number} · {s.title}
            </div>
          ))}
        </div>
        <div className="card pad">
          <small>目标产物数据集</small>
          {job.target_dataset_id ? (
            <div style={{ marginTop: 6 }}>
              <button
                className="textLink"
                onClick={() => {
                  onClose()
                  onOpenDataset(job.target_dataset_id!, job.target_revision_id || undefined)
                }}
              >
                {job.target_slug || `#${job.target_dataset_id}`} (v{job.target_version ?? 1}) →
              </button>
              <small>输出行数：{String(rs.output_rows ?? rs.entity_count ?? '—')}</small>
            </div>
          ) : (
            <p className="muted">—</p>
          )}
        </div>
      </div>

      {qr.before_quality && qr.after_quality && (
        <div className="card pad" style={{ marginBottom: 14 }}>
          <div className="inline" style={{ justifyContent: 'space-between', marginBottom: 8 }}>
            <strong style={{ fontSize: 14 }}>治理前后质量评分</strong>
            <span className={`pill ${(qr.quality_delta ?? 0) >= 0 ? 'mint' : 'rose'}`}>
              {qr.before_quality.overall_score} → {qr.after_quality.overall_score}（{(qr.quality_delta ?? 0) >= 0 ? '+' : ''}{qr.quality_delta ?? 0}）
            </span>
          </div>
          {stepMetrics.length > 0 && (
            <div className="scroll">
              <table>
                <thead><tr><th>步骤</th><th>算子</th><th>输入</th><th>输出</th><th>影响</th><th>移除</th></tr></thead>
                <tbody>
                  {stepMetrics.map((sm) => (
                    <tr key={sm.step_id}>
                      <td>{sm.title}</td><td><code>{sm.op}</code></td><td>{sm.input_count}</td>
                      <td>{sm.output_count}</td><td>{sm.affected_count}</td><td>{sm.removed_count}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}

      {logs.length > 0 && (
        <div style={{ marginBottom: 14 }}>
          <h3 style={{ fontSize: 14, margin: '0 0 8px' }}>AI 执行轨迹</h3>
          <div className="traceList">
            {logs.map((step, i) => (
              <div className="traceStep" key={i}>
                <span className={`pill ${step.status === 'OK' ? 'mint' : step.status === 'WARN' || step.status === 'FALLBACK' ? 'amber' : 'neutral'}`}>
                  {step.status}
                </span>
                <code>{step.step}</code>
                <span>{step.detail}</span>
              </div>
            ))}
          </div>
        </div>
      )}

      {Object.keys(colMap).length > 0 && (
        <div style={{ marginBottom: 14 }}>
          <h3 style={{ fontSize: 14, margin: '0 0 8px' }}>语义字段映射</h3>
          <div className="scroll">
            <table>
              <thead><tr><th>原始列名</th><th>标准目标列名</th></tr></thead>
              <tbody>
                {Object.entries(colMap).map(([k, v]) => (
                  <tr key={k}><td><code>{k}</code></td><td><code>{v}</code></td></tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {conformance.length > 0 && (
        <div style={{ marginBottom: 14 }}>
          <h3 style={{ fontSize: 14, margin: '0 0 8px' }}>主数据模型合规核验</h3>
          <div className="scroll">
            <table>
              <thead><tr><th>属性</th><th>必填</th><th>非空数</th><th>空值率</th><th>状态</th></tr></thead>
              <tbody>
                {conformance.map((c) => (
                  <tr key={c.attribute}>
                    <td><code>{c.attribute}</code></td>
                    <td>{c.required ? '是' : '否'}</td>
                    <td>{c.non_null}</td>
                    <td>{(c.null_rate * 100).toFixed(1)}%</td>
                    <td><span className={`pill ${c.status === 'PASS' ? 'mint' : 'amber'}`}>{c.status}</span></td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {job.error_message && <p className="error">{job.error_message}</p>}
      <footer>
        <button className="primary" onClick={onClose}>关闭</button>
      </footer>
    </Modal>
  )
}

function GovernanceJobModal({
  workspaceId,
  mode,
  editing,
  presetSkill,
  providers,
  models,
  skills,
  options,
  llmConfigured,
  close,
  done,
}: {
  workspaceId: number
  mode: 'DERIVED_DATASET' | 'MASTER_DATA'
  editing?: GovernanceJob
  presetSkill?: GovernanceSkill
  providers: GovernanceProvider[]
  models: MasterDataModel[]
  skills: GovernanceSkill[]
  options: DictOptionsMap
  llmConfigured: boolean
  close: () => void
  done: (job: GovernanceJob, isEdit: boolean) => void
}) {
  const isMaster = mode === 'MASTER_DATA'
  const domainOpts = options.master_domain || []
  const catOpts = options.ds_category || []

  const defaultProvider =
    editing?.provider_key ||
    presetSkill?.recommended_provider ||
    (llmConfigured && providers.some((p) => p.key === 'llm_ai_agent') ? 'llm_ai_agent' : providers[0]?.key || (isMaster ? 'builtin_master_entity' : 'builtin_merge_clean'))

  const [name, setName] = useState(editing?.name || '')
  const [desc, setDesc] = useState(editing?.description || '')
  const [aiPrompt, setAiPrompt] = useState(editing?.ai_prompt || '')
  const [skillId, setSkillId] = useState<string>(editing?.skill_id ? String(editing.skill_id) : presetSkill ? String(presetSkill.id) : '')
  const [providerKey, setProviderKey] = useState(defaultProvider)
  const [selectedDs, setSelectedDs] = useState<number[]>(editing?.source_inputs?.map((s) => s.dataset_id) || [])
  const [modelVerId, setModelVerId] = useState<string>(
    editing?.master_model_version_id
      ? String(editing.master_model_version_id)
      : isMaster && models[0]?.published_version_id
        ? String(models[0].published_version_id)
        : '',
  )
  const [masterDomain, setMasterDomain] = useState(editing?.master_domain || models[0]?.master_domain || domainOpts[0]?.code || 'subject')
  const [entityKeyField, setEntityKeyField] = useState(editing?.entity_key_field || models[0]?.entity_key_field || 'subject_id')
  const [dedupBy, setDedupBy] = useState(String((editing?.pipeline_spec?.dedup_by as string) || ''))
  const [conflictStrategy, setConflictStrategy] = useState(
    String((editing?.pipeline_spec?.conflict_strategy as string) || (presetSkill?.pipeline_template?.conflict_strategy as string) || 'latest_non_null'),
  )
  const [targetCategory, setTargetCategory] = useState(isMaster ? '主题主数据' : catOpts[0]?.code || '实验记录')
  const [autoRun, setAutoRun] = useState(!editing)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  const selectedModel = models.find((m) => String(m.published_version_id) === modelVerId)

  function onSelectSkill(sid: string) {
    setSkillId(sid)
    const sk = skills.find((s) => String(s.id) === sid)
    if (sk) {
      if (providers.some((p) => p.key === sk.recommended_provider)) {
        setProviderKey(sk.recommended_provider)
      }
      if (sk.pipeline_template?.conflict_strategy) {
        setConflictStrategy(String(sk.pipeline_template.conflict_strategy))
      }
    }
  }

  function onSelectModel(vid: string) {
    setModelVerId(vid)
    const mm = models.find((m) => String(m.published_version_id) === vid)
    if (mm) {
      setMasterDomain(mm.master_domain)
      setEntityKeyField(mm.entity_key_field)
    }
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
      const payload = {
        job_type: mode,
        name,
        description: desc,
        provider_key: providerKey,
        skill_id: skillId ? Number(skillId) : null,
        source_inputs: selectedDs.map((dataset_id) => ({ dataset_id })),
        master_model_version_id: isMaster && modelVerId ? Number(modelVerId) : null,
        master_domain: isMaster ? (selectedModel?.master_domain || masterDomain) : '',
        entity_key_field: isMaster ? (selectedModel?.entity_key_field || entityKeyField) : '',
        target_title: name,
        target_category: targetCategory,
        ai_prompt: aiPrompt,
        pipeline_spec: isMaster
          ? { conflict_strategy: conflictStrategy, trim_whitespace: true }
          : { dedup_by: dedupBy, drop_empty_rows: true, trim_whitespace: true },
        auto_run: editing ? false : autoRun,
      }
      const res = editing
        ? await api<GovernanceJob>(`/workspaces/${workspaceId}/ai/governance/jobs/${editing.id}`, 'PATCH', payload)
        : await api<GovernanceJob>(`/workspaces/${workspaceId}/ai/governance/jobs`, 'POST', payload)
      done(res, !!editing)
    } catch (err) {
      setError((err as Error).message)
      setBusy(false)
    }
  }

  return (
    <Modal title={editing ? `编辑治理任务 · ${editing.code}` : isMaster ? '构建主题主数据集（MDM）' : '发起派生数据集治理'} close={close} wide>
      <form onSubmit={submit}>
        <div className="pair">
          <label>
            治理任务 / 目标数据集名称 *
            <input required value={name} onChange={(e) => setName(e.target.value)} placeholder={isMaster ? '例如 受试者黄金主数据集' : '例如 多源融合观测集'} />
          </label>
          <label>
            复用治理技能（SKILL，可选）
            <select value={skillId} onChange={(e) => onSelectSkill(e.target.value)}>
              <option value="">不绑定 SKILL</option>
              {skills.map((s) => (
                <option key={s.id} value={s.id}>
                  {s.name} ({s.code} v{s.version}){s.visibility === 'PLATFORM' ? ' · 平台共享' : ''}
                </option>
              ))}
            </select>
          </label>
        </div>

        <div className="pair">
          <label>
            治理引擎（SPI）
            <select value={providerKey} onChange={(e) => setProviderKey(e.target.value)}>
              {providers.map((p) => (
                <option key={p.key} value={p.key}>{p.display_name} ({p.key})</option>
              ))}
            </select>
          </label>
          {isMaster ? (
            <label>
              绑定主数据模型版本（MDM）
              <select value={modelVerId} onChange={(e) => onSelectModel(e.target.value)}>
                <option value="">自定义主题域（不绑定模型）</option>
                {models.map((m) => (
                  <option key={m.published_version_id} value={m.published_version_id!}>
                    {m.name} ({m.code}@v{m.published_version}) · 主键 {m.entity_key_field}
                  </option>
                ))}
              </select>
            </label>
          ) : (
            <label>
              目标数据分类（字典）
              <select value={targetCategory} onChange={(e) => setTargetCategory(e.target.value)}>
                {catOpts.map((o) => <option key={o.code} value={o.code}>{o.label}</option>)}
              </select>
            </label>
          )}
        </div>

        {isMaster && selectedModel && (
          <div className="callout">
            <strong>已绑定规范：</strong>{selectedModel.name}（<code>{selectedModel.code}@v{selectedModel.published_version}</code>，
            主题域 <code>{selectedModel.master_domain}</code>，主键 <code>{selectedModel.entity_key_field}</code>，
            共 {selectedModel.attribute_count} 个标准属性）。
            {selectedModel.published_attributes && (
              <div className="tagChipRow" style={{ marginTop: 6 }}>
                {selectedModel.published_attributes.map((a) => (
                  <span key={a.name} className="tagBadge">{a.name} ({a.data_type})</span>
                ))}
              </div>
            )}
          </div>
        )}

        {isMaster ? (
          <div className="pair">
            {!selectedModel && (
              <>
                <label>
                  主数据主题域
                  <select value={masterDomain} onChange={(e) => setMasterDomain(e.target.value)}>
                    {domainOpts.map((o) => <option key={o.code} value={o.code}>{o.label} ({o.code})</option>)}
                  </select>
                </label>
                <label>
                  实体主键字段 *
                  <input required value={entityKeyField} onChange={(e) => setEntityKeyField(e.target.value)} placeholder="如 subject_id" />
                </label>
              </>
            )}
            <label>
              冲突字段融合策略
              <select value={conflictStrategy} onChange={(e) => setConflictStrategy(e.target.value)}>
                <option value="latest_non_null">后入非空优先（latest_non_null）</option>
                <option value="first_non_null">先入非空优先（first_non_null）</option>
                <option value="most_complete">记录最完整优先（most_complete）</option>
              </select>
            </label>
          </div>
        ) : (
          <label>
            去重键字段（可选，LLM 智能体也可自动识别）
            <input value={dedupBy} onChange={(e) => setDedupBy(e.target.value)} placeholder="如 sample_id" />
          </label>
        )}

        <div className="fieldBlock">
          <span className="fieldLabel">选择源数据集（可多选，支持多维筛选，已选 {selectedDs.length} 项）</span>
          <DatasetPicker
            workspaceId={workspaceId}
            options={options}
            selectedIds={selectedDs}
            compact
            defaultPageSize={6}
            onChange={(ids) => setSelectedDs(ids)}
          />
        </div>

        <label>
          AI 治理指令 / 业务规则补充（供 LLM 智能体理解）
          <textarea rows={2} value={aiPrompt} onChange={(e) => setAiPrompt(e.target.value)} placeholder="例如：把 participant_id 和 sample_id 统一对齐到 subject_id，保留最新有效观测记录" />
        </label>

        <label>
          任务说明
          <textarea rows={2} value={desc} onChange={(e) => setDesc(e.target.value)} placeholder="简述业务背景与治理目标" />
        </label>

        {!editing && (
          <label className="checkLine">
            <input type="checkbox" checked={autoRun} onChange={(e) => setAutoRun(e.target.checked)} />
            <span>创建后立即执行并生成目标数据集草稿与血缘关系</span>
          </label>
        )}

        {error && <p className="error">{error}</p>}
        <footer>
          <button type="button" onClick={close}>取消</button>
          <button className="primary" disabled={busy}>{busy ? '处理中…' : editing ? '保存任务修改' : '创建治理任务'}</button>
        </footer>
      </form>
    </Modal>
  )
}
