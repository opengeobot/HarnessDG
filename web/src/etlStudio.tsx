import { useEffect, useMemo, useState } from 'react'
import {
  AlertTriangle,
  ArrowDown,
  ArrowRight,
  ArrowUp,
  CheckCircle2,
  Database,
  Eye,
  Plus,
  ShieldAlert,
  Sparkles,
  Trash2,
  Wand2,
} from 'lucide-react'
import {
  api,
  Card,
  DictOptionsMap,
  EtlCatalog,
  EtlInspection,
  EtlOperatorDef,
  EtlPlanResult,
  EtlPreviewResult,
  EtlRecipeDef,
  EtlStep,
  GovernanceJob,
  GovernanceSkill,
  MasterDataModel,
  modalityLabels,
  QualityScoreCard,
  size,
} from './api'
import { DatasetPicker } from './datasetPicker'

const QUICK_GOALS = [
  '自动清理空白、过滤空行、脱敏手机号邮箱并去重',
  '识别同义主键字段，按主数据模型融合为黄金主数据',
  '长文本降噪切块、脱敏敏感信息并由 AI 提取主题标签',
  '过滤损坏与低分辨率图像，去重并按 sample_id 多模态对齐',
]

export function EtlStudio({
  workspaceId,
  canEdit,
  models,
  skills,
  options,
  llmConfigured,
  refreshKey = 0,
  presetSkill,
  onClearPreset,
  onJobCompleted,
  onOpenDataset,
}: {
  workspaceId: number
  canEdit: boolean
  models: MasterDataModel[]
  skills: GovernanceSkill[]
  options: DictOptionsMap
  llmConfigured: boolean
  refreshKey?: number
  presetSkill?: GovernanceSkill | null
  onClearPreset?: () => void
  onJobCompleted: (job: GovernanceJob) => void
  onOpenDataset: (did: number, rid?: number) => void
}) {
  const [step, setStep] = useState<1 | 2 | 3 | 4>(1)
  const [catalog, setCatalog] = useState<EtlCatalog>({ operators: [], recipes: [] })
  const [selectedDs, setSelectedDs] = useState<number[]>([])
  const [selectedCards, setSelectedCards] = useState<Card[]>([])
  const [selectedRecipe, setSelectedRecipe] = useState<string>('')
  const [inspection, setInspection] = useState<EtlInspection | null>(null)

  const [jobType, setJobType] = useState<'DERIVED_DATASET' | 'MASTER_DATA'>('DERIVED_DATASET')
  const [modelVerId, setModelVerId] = useState<string>('')
  const [skillId, setSkillId] = useState<string>('')
  const [outputFormat, setOutputFormat] = useState<'csv' | 'jsonl'>('csv')
  const [userGoal, setUserGoal] = useState('')
  const [planNote, setPlanNote] = useState('')
  const [etlSteps, setEtlSteps] = useState<EtlStep[]>([])
  const [addOpKey, setAddOpKey] = useState('clean_text')

  const [preview, setPreview] = useState<EtlPreviewResult | null>(null)
  const [sampleTab, setSampleTab] = useState<'after' | 'before' | 'rejected'>('after')

  const [targetName, setTargetName] = useState('')
  const [targetCategory, setTargetCategory] = useState((options.ds_category || [])[0]?.code || '实验记录')
  const [targetDesc, setTargetDesc] = useState('')
  const [doneJob, setDoneJob] = useState<GovernanceJob | null>(null)

  const [busy, setBusy] = useState(false)
  const [busyLabel, setBusyLabel] = useState('')
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')

  useEffect(() => {
    api<EtlCatalog>(`/workspaces/${workspaceId}/ai/etl/catalog`)
      .then((c) => {
        setCatalog(c)
        if (c.operators.length) setAddOpKey(c.operators[0].op)
      })
      .catch((e) => setError((e as Error).message))
  }, [workspaceId])

  useEffect(() => {
    if (presetSkill) {
      setSkillId(String(presetSkill.id))
      if (presetSkill.applicable_mode === 'MASTER_DATA') setJobType('MASTER_DATA')
      if (presetSkill.etl_steps_template && presetSkill.etl_steps_template.length > 0) {
        setEtlSteps(presetSkill.etl_steps_template.map((s, i) => ({ ...s, id: s.id || `s${i + 1}` })))
        setPlanNote(`已从技能「${presetSkill.name}」预置 ${presetSkill.etl_steps_template.length} 个加工步骤`)
      }
      setNotice(`已加载治理技能「${presetSkill.name}」，请勾选源数据集并探查后继续。`)
      onClearPreset?.()
    }
  }, [presetSkill])

  const opMap = useMemo(() => {
    const m: Record<string, EtlOperatorDef> = {}
    for (const o of catalog.operators) m[o.op] = o
    return m
  }, [catalog.operators])

  const publishedModels = models.filter((m) => !!m.published_version_id)
  const publishedSkills = skills.filter((s) => s.state === 'PUBLISHED')
  const catOpts = options.ds_category || []

  function goToStep(next: 1 | 2 | 3 | 4) {
    setStep(next)
    setNotice('')
    setError('')
  }

  function applyRecipe(rec: EtlRecipeDef) {
    setSelectedRecipe(rec.key)
    setJobType(rec.job_type)
    setOutputFormat(rec.output_format)
    setUserGoal(rec.default_goal)
    setEtlSteps(rec.steps.map((s, i) => ({ ...s, id: s.id || `s${i + 1}`, params: { ...(s.params || {}) } })))
    setPlanNote(`已选择配方「${rec.name}」，可继续由 AI 结合源数据探查结果智能调优。`)
    if (rec.job_type === 'MASTER_DATA' && !modelVerId && publishedModels[0]?.published_version_id) {
      setModelVerId(String(publishedModels[0].published_version_id))
      setTargetCategory('主题主数据')
    }
  }

  async function runInspect(goNext = true) {
    if (!selectedDs.length) {
      setError('请先勾选至少 1 个源数据集')
      return
    }
    setBusy(true)
    setBusyLabel('正在探查多模态数据与诊断质量问题…')
    setError('')
    try {
      const res = await api<EtlInspection>(`/workspaces/${workspaceId}/ai/etl/inspect`, 'POST', {
        source_inputs: selectedDs.map((dataset_id) => ({ dataset_id })),
      })
      setInspection(res)
      if (!targetName) {
        const firstDs = selectedCards[0]
        setTargetName(firstDs ? `${firstDs.title}_治理规范版` : '多模态高质量治理集')
      }
      if (goNext) {
        setNotice(
          `探查完成：识别 ${res.modalities.map((m) => modalityLabels[m] || m).join(' / ')} 模态，共 ${res.total_records} 条记录，发现 ${res.issues.length} 项待治理问题。`,
        )
      }
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
      setBusyLabel('')
    }
  }

  async function runAiPlan(refineExisting = false) {
    if (!selectedDs.length) {
      setError('请先返回步骤 1 选择源数据集')
      return
    }
    setBusy(true)
    setBusyLabel(refineExisting ? 'AI 正在按您的指令微调加工步骤…' : 'AI 正在基于探查结果规划 ETL 流水线…')
    setError('')
    try {
      const res = await api<EtlPlanResult>(`/workspaces/${workspaceId}/ai/etl/plan`, 'POST', {
        source_inputs: selectedDs.map((dataset_id) => ({ dataset_id })),
        user_goal: userGoal,
        job_type: jobType,
        recipe_key: refineExisting ? '' : selectedRecipe,
        current_steps: refineExisting ? etlSteps : [],
        master_model_version_id: jobType === 'MASTER_DATA' && modelVerId ? Number(modelVerId) : null,
        skill_id: skillId ? Number(skillId) : null,
      })
      setEtlSteps(res.etl_steps)
      setOutputFormat(res.recommended_output_format || outputFormat)
      if (res.inspection) setInspection(res.inspection)
      setPlanNote(
        `${res.llm_used ? `AI 规划（${res.model} · ${res.latency_ms}ms）` : '智能规则规划'}：${res.rationale}`,
      )
      setPreview(null)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
      setBusyLabel('')
    }
  }

  async function runPreview() {
    if (!selectedDs.length) {
      setError('请先选择源数据集')
      return
    }
    setBusy(true)
    setBusyLabel('正在沙箱试运行加工流水线并计算四维质量评分…')
    setError('')
    try {
      const res = await api<EtlPreviewResult>(`/workspaces/${workspaceId}/ai/etl/preview`, 'POST', {
        source_inputs: selectedDs.map((dataset_id) => ({ dataset_id })),
        etl_steps: etlSteps,
        master_model_version_id: jobType === 'MASTER_DATA' && modelVerId ? Number(modelVerId) : null,
      })
      setPreview(res)
      setSampleTab('after')
      setStep(3)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
      setBusyLabel('')
    }
  }

  async function runExecuteJob() {
    if (!targetName.trim()) {
      setError('请输入目标高质量数据集名称')
      return
    }
    if (!selectedDs.length) {
      setError('请至少选择一个源数据集')
      return
    }
    setBusy(true)
    setBusyLabel('正在执行全量多模态 ETL 加工并生成规范数据集与血缘…')
    setError('')
    try {
      const selModel = publishedModels.find((m) => String(m.published_version_id) === modelVerId)
      const mods = inspection?.modalities || ['tabular']
      const modMap: Record<string, string> = {
        tabular: '表格',
        image: '图像',
        text: '文本',
        audio: '音频',
        video: '视频',
        binary: '多模态',
      }
      const computedModality = mods.length >= 2 ? '多模态' : modMap[mods[0]] || '表格'
      const created = await api<GovernanceJob>(`/workspaces/${workspaceId}/ai/governance/jobs`, 'POST', {
        job_type: jobType,
        name: targetName.trim(),
        description: targetDesc.trim() || planNote,
        provider_key: 'multimodal_etl_engine',
        skill_id: skillId ? Number(skillId) : null,
        source_inputs: selectedDs.map((dataset_id) => ({ dataset_id })),
        source_modalities: mods,
        etl_steps: etlSteps,
        output_format: outputFormat,
        master_model_version_id: jobType === 'MASTER_DATA' && modelVerId ? Number(modelVerId) : null,
        master_domain: jobType === 'MASTER_DATA' ? selModel?.master_domain || 'subject' : '',
        entity_key_field: jobType === 'MASTER_DATA' ? selModel?.entity_key_field || 'subject_id' : '',
        target_title: targetName.trim(),
        target_modality: computedModality,
        target_category: jobType === 'MASTER_DATA' ? '主题主数据' : targetCategory,
        ai_prompt: userGoal,
        auto_run: true,
      })
      setDoneJob(created)
      setStep(4)
      setNotice('')
      onJobCompleted(created)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
      setBusyLabel('')
    }
  }

  async function distillFromDone() {
    if (!doneJob) return
    setBusy(true)
    setError('')
    try {
      const res = await api<GovernanceSkill>(`/workspaces/${workspaceId}/ai/governance/jobs/${doneJob.id}/distill-skill`, 'POST', {
        publish_now: false,
      })
      setNotice(`已将本次加工流程沉淀为可复用技能「${res.name}」（${res.code}），可在「治理技能库 (SKILL)」中发布共享。`)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
    }
  }

  function addStep() {
    const def = opMap[addOpKey]
    if (!def) return
    const next: EtlStep = {
      id: `s${Date.now().toString(36).slice(-4)}`,
      op: def.op,
      title: def.name,
      enabled: true,
      params: JSON.parse(JSON.stringify(def.default_params || {})),
    }
    setEtlSteps((prev) => [...prev, next])
    setPreview(null)
  }

  function moveStep(idx: number, dir: -1 | 1) {
    setEtlSteps((prev) => {
      const copy = [...prev]
      const target = idx + dir
      if (target < 0 || target >= copy.length) return prev
      const tmp = copy[idx]
      copy[idx] = copy[target]
      copy[target] = tmp
      return copy
    })
    setPreview(null)
  }

  function updateStep(idx: number, patch: Partial<EtlStep>) {
    setEtlSteps((prev) => prev.map((s, i) => (i === idx ? { ...s, ...patch } : s)))
    setPreview(null)
  }

  function updateStepParam(idx: number, key: string, value: unknown) {
    setEtlSteps((prev) =>
      prev.map((s, i) => (i === idx ? { ...s, params: { ...(s.params || {}), [key]: value } } : s)),
    )
    setPreview(null)
  }

  function removeStep(idx: number) {
    setEtlSteps((prev) => prev.filter((_, i) => i !== idx))
    setPreview(null)
  }

  function applyIssueQuickFix(op: string, params: Record<string, unknown>, title: string) {
    const exists = etlSteps.some((s) => s.op === op)
    if (!exists) {
      const def = opMap[op]
      setEtlSteps((prev) => [
        ...prev,
        {
          id: `s${Date.now().toString(36).slice(-4)}`,
          op,
          title: def?.name || title,
          enabled: true,
          params: { ...(def?.default_params || {}), ...params },
        },
      ])
    }
    setStep(2)
  }

  function renderSampleTable(rows: Record<string, unknown>[]) {
    if (!rows.length) return <p className="muted">暂无样本记录</p>
    const cols = Array.from(
      rows.reduce((acc, r) => {
        Object.keys(r).forEach((k) => acc.add(k))
        return acc
      }, new Set<string>()),
    ).slice(0, 10)
    return (
      <div className="scroll">
        <table>
          <thead>
            <tr>
              {cols.map((c) => (
                <th key={c}><code>{c}</code></th>
              ))}
            </tr>
          </thead>
          <tbody>
            {rows.map((r, i) => (
              <tr key={i}>
                {cols.map((c) => {
                  const v = r[c]
                  const s = v === null || v === undefined ? '' : typeof v === 'object' ? JSON.stringify(v) : String(v)
                  return (
                    <td key={c} className="wrap sampleDataCell" style={{ maxWidth: 220 }}>
                      {s.length > 90 ? s.slice(0, 90) + '…' : s || '—'}
                    </td>
                  )
                })}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    )
  }

  return (
    <div className="pageStack">
      <div className="etlStepper" role="tablist" aria-label="AI 多模态 ETL 加工向导">
        {[
          { n: 1, title: '1. 选源与智能探查', sub: '识别模态与问题诊断' },
          { n: 2, title: '2. AI 规划与步骤编排', sub: '零代码可视加工链' },
          { n: 3, title: '3. 试运行与质量对比', sub: '沙箱预览与评分门禁' },
          { n: 4, title: '4. 确认落库与沉淀', sub: '生成数据集与 SKILL' },
        ].map((item) => (
          <button
            key={item.n}
            type="button"
            role="tab"
            aria-selected={step === item.n}
            className={`etlStepTab ${step === item.n ? 'active' : step > item.n ? 'done' : ''}`}
            onClick={() => goToStep(item.n as 1 | 2 | 3 | 4)}
          >
            <strong>{item.title}</strong>
            <small>{item.sub}</small>
          </button>
        ))}
      </div>

      {error && <p className="error">{error}</p>}
      {notice && !busy && <p className="callout">{notice}</p>}
      {busy && busyLabel && (
        <div className="callout">
          <strong>执行中：</strong>{busyLabel}
        </div>
      )}

      {/* ==================== STEP 1: Select Sources & Inspect ==================== */}
      {step === 1 && (
        <div className="pageStack">
          <section className="card pad">
            <div className="introSectionHead">
              <div>
                <h2>一键选择加工配方（面向非技术人员）</h2>
                <p className="muted" style={{ margin: '4px 0 0' }}>
                  无需编写 SQL 或 Python，选择业务场景配方后即可自动预置加工步骤。
                </p>
              </div>
              <span className={`pill ${llmConfigured ? 'mint' : 'amber'}`}>
                <Sparkles size={13} /> {llmConfigured ? 'AI 智能规划已就绪' : '规则兜底模式'}
              </span>
            </div>
            <div className="recipeGrid">
              {catalog.recipes.map((rec) => (
                <button
                  key={rec.key}
                  type="button"
                  className={`recipeCard ${selectedRecipe === rec.key ? 'active' : ''}`}
                  onClick={() => applyRecipe(rec)}
                >
                  <div className="inline" style={{ justifyContent: 'space-between', width: '100%' }}>
                    <b>{rec.name}</b>
                    <span className="pill neutral">{rec.output_format.toUpperCase()}</span>
                  </div>
                  <p>{rec.description}</p>
                  <div className="tagChipRow">
                    {rec.modalities.slice(0, 3).map((m) => (
                      <span key={m} className={`modalityBadge mod-${m}`}>{modalityLabels[m] || m}</span>
                    ))}
                  </div>
                </button>
              ))}
            </div>
          </section>

          <section className="card pad">
            <div className="introSectionHead">
              <div>
                <h2>选择源数据集（可多选，支持混合模态）</h2>
                <p className="muted" style={{ margin: '4px 0 0' }}>
                  支持按名称/标识模糊匹配，以及按分类、模态、标签、形态组合筛选，跨页保留已选项目。
                </p>
              </div>
              <span className="pill neutral">已选 {selectedDs.length} 项</span>
            </div>
            <DatasetPicker
              workspaceId={workspaceId}
              options={options}
              selectedIds={selectedDs}
              refreshKey={refreshKey}
              defaultPageSize={8}
              onChange={(ids, cards) => {
                setSelectedDs(ids)
                setSelectedCards(cards)
                setInspection(null)
                setPreview(null)
              }}
            />

            <div className="inline" style={{ marginTop: 14, justifyContent: 'flex-end' }}>
              <button
                type="button"
                className="primary"
                disabled={busy || !selectedDs.length}
                onClick={() => runInspect(true)}
              >
                <Wand2 size={15} /> 智能探查多模态数据
              </button>
              <button
                type="button"
                disabled={!selectedDs.length}
                onClick={() => goToStep(2)}
              >
                下一步：编排加工步骤 <ArrowRight size={14} />
              </button>
            </div>
          </section>

          {inspection && (
            <section className="card pad">
              <div className="introSectionHead">
                <h2>多模态探查与质量诊断结果</h2>
                <button
                  type="button"
                  className="primary compactBtn"
                  onClick={() => {
                    setStep(2)
                    if (!etlSteps.length) runAiPlan(false)
                  }}
                >
                  根据诊断结果让 AI 编排步骤 <ArrowRight size={13} />
                </button>
              </div>
              <div className="etlKpi">
                <div>
                  <small>识别模态</small>
                  <b>{inspection.modalities.map((m) => modalityLabels[m] || m).join(' / ')}</b>
                </div>
                <div>
                  <small>文件总数 / 容量</small>
                  <b>{inspection.total_files} / {size(inspection.total_bytes)}</b>
                </div>
                <div>
                  <small>抽取统一记录数</small>
                  <b>{inspection.total_records}</b>
                </div>
                <div>
                  <small>治理前综合评分</small>
                  <b>{inspection.before_quality?.overall_score ?? '—'} 分</b>
                </div>
              </div>

              <h3 style={{ fontSize: 14, margin: '16px 0 8px' }}>
                识别到的待治理问题（{inspection.issues.length}）
              </h3>
              {inspection.issues.length ? (
                <div className="issueList">
                  {inspection.issues.map((iss, i) => (
                    <div key={i} className={`issueCard sev-${iss.severity}`}>
                      <div className="inline" style={{ justifyContent: 'space-between', width: '100%' }}>
                        <div className="inline">
                          {iss.severity === 'high' ? <ShieldAlert size={15} /> : <AlertTriangle size={15} />}
                          <b>{iss.title}</b>
                          <span className={`pill ${iss.severity === 'high' ? 'rose' : iss.severity === 'medium' ? 'amber' : 'neutral'}`}>
                            {iss.severity === 'high' ? '高风险' : iss.severity === 'medium' ? '建议处理' : '提示'}
                          </span>
                        </div>
                        {canEdit && (
                          <button
                            type="button"
                            className="compactBtn"
                            onClick={() => applyIssueQuickFix(iss.suggested_op, iss.suggested_params, iss.title)}
                          >
                            一键加入修复步骤
                          </button>
                        )}
                      </div>
                      <small>{iss.detail}</small>
                    </div>
                  ))}
                </div>
              ) : (
                <p className="callout"><CheckCircle2 size={15} /> 未检测到显著质量风险，可直接进行特征衍生或主数据融合。</p>
              )}
            </section>
          )}
        </div>
      )}

      {/* ==================== STEP 2: AI Planning & No-Code Step Builder ==================== */}
      {step === 2 && (
        <div className="pageStack">
          <section className="card pad">
            <h2 style={{ marginBottom: 12 }}>AI 辅助规划加工流程（自然语言驱动）</h2>
            <div className="pair">
              <label>
                目标治理模式
                <select value={jobType} onChange={(e) => setJobType(e.target.value as 'DERIVED_DATASET' | 'MASTER_DATA')}>
                  <option value="DERIVED_DATASET">模式一：派生高质量多模态数据集</option>
                  <option value="MASTER_DATA">模式二：按主数据规范构建黄金主数据集 (MDM)</option>
                </select>
              </label>
              <label>
                标准输出格式
                <select value={outputFormat} onChange={(e) => setOutputFormat(e.target.value as 'csv' | 'jsonl')}>
                  <option value="csv">CSV（推荐纯表格 / 主数据）</option>
                  <option value="jsonl">JSONL（推荐文本切块 / 图像音视频多模态）</option>
                </select>
              </label>
            </div>
            <div className="pair">
              <label>
                复用治理技能（SKILL，可选）
                <select
                  value={skillId}
                  onChange={(e) => {
                    const sid = e.target.value
                    setSkillId(sid)
                    const sk = publishedSkills.find((x) => String(x.id) === sid)
                    if (sk?.etl_steps_template?.length) {
                      setEtlSteps(sk.etl_steps_template.map((s, i) => ({ ...s, id: s.id || `s${i + 1}` })))
                      setPlanNote(`已应用技能「${sk.name}」的预设加工步骤。`)
                    }
                  }}
                >
                  <option value="">不预设 SKILL</option>
                  {publishedSkills.map((s) => (
                    <option key={s.id} value={s.id}>
                      {s.name} ({s.code}){s.visibility === 'PLATFORM' ? ' · 平台共享' : ''}
                    </option>
                  ))}
                </select>
              </label>
              {jobType === 'MASTER_DATA' ? (
                <label>
                  绑定已发布主数据模型（MDM）
                  <select value={modelVerId} onChange={(e) => setModelVerId(e.target.value)}>
                    <option value="">自动识别主题域</option>
                    {publishedModels.map((m) => (
                      <option key={m.published_version_id} value={m.published_version_id!}>
                        {m.name} ({m.code}@v{m.published_version})
                      </option>
                    ))}
                  </select>
                </label>
              ) : (
                <label>
                  目标数据集分类（字典）
                  <select value={targetCategory} onChange={(e) => setTargetCategory(e.target.value)}>
                    {catOpts.map((o) => (
                      <option key={o.code} value={o.code}>{o.label}</option>
                    ))}
                  </select>
                </label>
              )}
            </div>

            <label>
              用自然语言描述您的数据加工目标
              <textarea
                rows={2}
                value={userGoal}
                onChange={(e) => setUserGoal(e.target.value)}
                placeholder="例如：帮我清理多余空格、脱敏手机号和邮箱、过滤分辨率低于 128x128 的图片并去重，最后按 sample_id 对齐"
              />
            </label>
            <div className="tagChipRow" style={{ marginTop: 8, marginBottom: 12 }}>
              {QUICK_GOALS.map((g) => (
                <button key={g} type="button" className="quickChip" onClick={() => setUserGoal(g)}>
                  {g}
                </button>
              ))}
            </div>

            <div className="inline">
              <button
                type="button"
                className="primary"
                disabled={busy || !canEdit || !selectedDs.length}
                onClick={() => runAiPlan(false)}
              >
                <Sparkles size={15} /> AI 生成加工流水线
              </button>
              {etlSteps.length > 0 && (
                <button
                  type="button"
                  disabled={busy || !canEdit || !selectedDs.length}
                  onClick={() => runAiPlan(true)}
                >
                  <Wand2 size={14} /> AI 微调当前步骤
                </button>
              )}
            </div>
            {planNote && <p className="callout" style={{ marginTop: 12 }}>{planNote}</p>}
          </section>

          <section className="card pad">
            <div className="introSectionHead">
              <h2>可视化零代码加工步骤链（{etlSteps.length} 步）</h2>
              <div className="inline">
                <select aria-label="选择算子" value={addOpKey} onChange={(e) => setAddOpKey(e.target.value)}>
                  {catalog.operators.map((op) => (
                    <option key={op.op} value={op.op}>[{op.category}] {op.name}</option>
                  ))}
                </select>
                <button type="button" className="compactBtn" onClick={addStep}>
                  <Plus size={14} /> 添加步骤
                </button>
              </div>
            </div>

            {etlSteps.length ? (
              <div className="etlStepList">
                {etlSteps.map((s, idx) => {
                  const def = opMap[s.op]
                  return (
                    <div key={`${s.id}-${idx}`} className={`etlStepCard ${s.enabled ? '' : 'disabled'}`}>
                      <div className="etlStepHead">
                        <div className="inline">
                          <input
                            type="checkbox"
                            aria-label={`启用步骤 ${idx + 1}`}
                            checked={s.enabled}
                            onChange={(e) => updateStep(idx, { enabled: e.target.checked })}
                          />
                          <span className="pill neutral">#{idx + 1}</span>
                          <input
                            className="stepTitleInput"
                            aria-label={`步骤 ${idx + 1} 标题`}
                            value={s.title}
                            onChange={(e) => updateStep(idx, { title: e.target.value })}
                          />
                          <code>{s.op}</code>
                          {def?.modalities?.slice(0, 3).map((m) => (
                            <span key={m} className={`modalityBadge mod-${m}`}>{modalityLabels[m] || m}</span>
                          ))}
                        </div>
                        <div className="inline" style={{ gap: 4 }}>
                          <button type="button" className="icon" title="上移" disabled={idx === 0} onClick={() => moveStep(idx, -1)}>
                            <ArrowUp size={14} />
                          </button>
                          <button type="button" className="icon" title="下移" disabled={idx === etlSteps.length - 1} onClick={() => moveStep(idx, 1)}>
                            <ArrowDown size={14} />
                          </button>
                          <button type="button" className="icon" title="删除步骤" onClick={() => removeStep(idx)}>
                            <Trash2 size={14} />
                          </button>
                        </div>
                      </div>
                      {def && <small className="muted">{def.description}</small>}
                      <StepParamEditor step={s} onChange={(k, v) => updateStepParam(idx, k, v)} />
                    </div>
                  )
                })}
              </div>
            ) : (
              <div className="blank">
                <b>尚未编排任何加工步骤</b>
                <span>点击上方「AI 生成加工流水线」，或从右上角下拉手动添加算子。</span>
              </div>
            )}

            <div className="inline" style={{ marginTop: 16, justifyContent: 'space-between' }}>
              <button type="button" onClick={() => setStep(1)}>上一步：选源探查</button>
              <button
                type="button"
                className="primary"
                disabled={busy || !selectedDs.length}
                onClick={runPreview}
              >
                <Eye size={15} /> 试运行预览（不落库）
              </button>
            </div>
          </section>
        </div>
      )}

      {/* ==================== STEP 3: Sandbox Preview & Quality Comparison ==================== */}
      {step === 3 && (
        <div className="pageStack">
          {!preview ? (
            <section className="card blank">
              <b>尚未执行试运行预览</b>
              <span>点击按钮在内存中沙箱执行当前步骤链，对比治理前后质量评分与样本效果。</span>
              <button type="button" className="primary" disabled={busy || !selectedDs.length} onClick={runPreview}>
                <Eye size={15} /> 立即试运行预览
              </button>
            </section>
          ) : (
            <>
              <section className="card pad">
                <div className="introSectionHead">
                  <h2>治理前后质量评分对比</h2>
                  <span className={`pill ${preview.quality_gate.passed ? 'mint' : 'amber'}`}>
                    {preview.quality_gate.passed ? '质量门禁通过' : '建议进一步优化'}
                  </span>
                </div>
                <div className="qualityCompareGrid">
                  <div className="scoreBanner">
                    <div className="scoreBox">
                      <small>治理前</small>
                      <strong>{preview.before_quality.overall_score}</strong>
                    </div>
                    <ArrowRight size={20} className="muted" />
                    <div className="scoreBox after">
                      <small>治理后</small>
                      <strong>{preview.after_quality.overall_score}</strong>
                    </div>
                    <span className={`pill ${preview.quality_delta >= 0 ? 'mint' : 'rose'}`}>
                      {preview.quality_delta >= 0 ? '+' : ''}{preview.quality_delta} 分
                    </span>
                  </div>
                  <div className="dimBars">
                    <QualityBar label="完整性" before={preview.before_quality} after={preview.after_quality} k="completeness" />
                    <QualityBar label="唯一性" before={preview.before_quality} after={preview.after_quality} k="uniqueness" />
                    <QualityBar label="规范与脱敏" before={preview.before_quality} after={preview.after_quality} k="standardization" />
                    <QualityBar label="多模态有效性" before={preview.before_quality} after={preview.after_quality} k="multimodal_validity" />
                  </div>
                </div>
                <div className="tagChipRow" style={{ marginTop: 12 }}>
                  <span className="metaPill">输入 {preview.input_count} 条</span>
                  <span className="metaPill">输出 {preview.output_count} 条</span>
                  <span className="metaPill">剔除/拦截 {preview.rejected_samples.length} 条</span>
                  <span className="metaPill">零拷贝关联合格原件 {preview.curated_asset_count} 个</span>
                </div>
              </section>

              <section className="card pad">
                <h2 style={{ marginBottom: 10 }}>ETL 加工步骤漏斗与耗时</h2>
                <div className="scroll">
                  <table>
                    <thead>
                      <tr><th>步骤</th><th>算子</th><th className="numCell">输入</th><th className="numCell">输出</th><th className="numCell">影响</th><th className="numCell">移除</th><th className="numCell">耗时</th><th>执行说明</th></tr>
                    </thead>
                    <tbody>
                      {preview.step_metrics.map((sm) => (
                        <tr key={sm.step_id}>
                          <td><b>{sm.title}</b></td>
                          <td><code>{sm.op}</code></td>
                          <td className="numCell">{sm.input_count}</td>
                          <td className="numCell">{sm.output_count}</td>
                          <td className="numCell">{sm.affected_count}</td>
                          <td className="numCell">{sm.removed_count}</td>
                          <td className="numCell">{sm.duration_ms}ms</td>
                          <td className="wrap"><span className="sampleDataCell">{sm.summary}</span></td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </section>

              <section className="card pad">
                <div className="introSectionHead">
                  <h2>质量门禁核验</h2>
                  <small className="muted">{preview.quality_gate.summary}</small>
                </div>
                <div className="gateGrid">
                  {preview.quality_gate.checks.map((c) => (
                    <div key={c.key} className={`gateItem ${c.passed ? 'pass' : 'warn'}`}>
                      <CheckCircle2 size={15} />
                      <div>
                        <b>{c.label}</b>
                        <small>{c.detail}</small>
                      </div>
                    </div>
                  ))}
                </div>
              </section>

              <section className="card pad">
                <div className="introSectionHead">
                  <div>
                    <h2 style={{ margin: 0 }}>样本效果对照（治理前 / 治理后 / 被过滤）</h2>
                    <small className="muted">
                      {sampleTab === 'after'
                        ? `仅展示前 ${preview.after_samples.length} / ${preview.output_count} 条`
                        : sampleTab === 'before'
                          ? `仅展示前 ${preview.before_samples.length} / ${preview.input_count} 条`
                          : `展示前 ${preview.rejected_samples.length} 条被拦截记录`}
                    </small>
                  </div>
                  <div className="tabs" style={{ margin: 0, borderBottom: 0 }}>
                    <button type="button" className={sampleTab === 'after' ? 'active' : ''} onClick={() => setSampleTab('after')}>
                      治理后样本 <span>{preview.after_samples.length}</span>
                    </button>
                    <button type="button" className={sampleTab === 'before' ? 'active' : ''} onClick={() => setSampleTab('before')}>
                      治理前样本 <span>{preview.before_samples.length}</span>
                    </button>
                    <button type="button" className={sampleTab === 'rejected' ? 'active' : ''} onClick={() => setSampleTab('rejected')}>
                      被剔除记录 <span>{preview.rejected_samples.length}</span>
                    </button>
                  </div>
                </div>
                {sampleTab === 'after' && renderSampleTable(preview.after_samples)}
                {sampleTab === 'before' && renderSampleTable(preview.before_samples)}
                {sampleTab === 'rejected' && (
                  preview.rejected_samples.length ? (
                    <div className="scroll">
                      <table>
                        <thead><tr><th>拦截步骤</th><th>剔除原因</th><th>记录摘要</th></tr></thead>
                        <tbody>
                          {preview.rejected_samples.map((rej, i) => (
                            <tr key={i}>
                              <td><span className="pill amber">{rej.step}</span></td>
                              <td><small>{rej.reason}</small></td>
                              <td className="wrap"><small><code>{JSON.stringify(rej.record).slice(0, 160)}</code></small></td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                  ) : <p className="muted">本次试运行无被剔除记录。</p>
                )}
              </section>

              <div className="inline" style={{ justifyContent: 'space-between' }}>
                <button type="button" onClick={() => setStep(2)}>返回调整步骤</button>
                <div className="inline">
                  <button type="button" disabled={busy} onClick={runPreview}>重新试运行</button>
                  <button type="button" className="primary" onClick={() => setStep(4)}>
                    质量满意，前往确认落库 <ArrowRight size={14} />
                  </button>
                </div>
              </div>
            </>
          )}
        </div>
      )}

      {/* ==================== STEP 4: Confirm Commit & Distill SKILL ==================== */}
      {step === 4 && (
        <div className="pageStack">
          {!doneJob ? (
            <section className="card pad">
              <h2 style={{ marginBottom: 12 }}>确认执行并生成规范高质量数据集</h2>
              <div className="pair">
                <label>
                  目标数据集名称 *
                  <input
                    required
                    value={targetName}
                    onChange={(e) => setTargetName(e.target.value)}
                    placeholder="如 多模态高质量观测集_v1"
                  />
                </label>
                <label>
                  输出格式与模式
                  <input
                    disabled
                    value={`${jobType === 'MASTER_DATA' ? '主题主数据集 (MDM)' : 'AI 派生高质量数据集'} · ${outputFormat.toUpperCase()}`}
                  />
                </label>
              </div>
              <label>
                数据集简介 / 治理说明
                <textarea
                  rows={3}
                  value={targetDesc}
                  onChange={(e) => setTargetDesc(e.target.value)}
                  placeholder="说明本高质量数据集的来源、清洗规则与适用场景"
                />
              </label>
              <div className="callout" style={{ marginTop: 12 }}>
                将使用 <code>multimodal_etl_engine</code> 执行 <strong>{etlSteps.filter((s) => s.enabled).length}</strong> 个加工步骤，
                自动创建目标数据集草稿、写入四维质量对比报告与上下游血缘关系，并对合格多模态原件执行<strong>零拷贝关联</strong>。
              </div>
              <div className="inline" style={{ marginTop: 16, justifyContent: 'space-between' }}>
                <button type="button" onClick={() => setStep(3)}>上一步：质量预览</button>
                <button
                  type="button"
                  className="primary"
                  disabled={busy || !canEdit}
                  onClick={runExecuteJob}
                >
                  <Database size={15} /> 确认执行并生成规范数据集
                </button>
              </div>
            </section>
          ) : (
            <section className="card pad">
              <div className="inline" style={{ marginBottom: 12 }}>
                <CheckCircle2 size={22} color="#16a34a" />
                <h2 style={{ margin: 0 }}>规范高质量数据集已生成</h2>
                {doneJob.quality_score != null && (
                  <span className="pill mint">质量评分 {doneJob.quality_score}</span>
                )}
              </div>
              <p className="muted">
                任务编号 <code>{doneJob.code}</code> 已完成执行，目标数据集{' '}
                <code>{doneJob.target_slug || doneJob.name}</code> 已入库为草稿版本并记录完整血缘与四维质量报告。
              </p>
              <div className="inline" style={{ marginTop: 14 }}>
                {doneJob.target_dataset_id && (
                  <button
                    type="button"
                    className="primary"
                    onClick={() => onOpenDataset(doneJob.target_dataset_id!, doneJob.target_revision_id || undefined)}
                  >
                    查看生成的数据集 <ArrowRight size={14} />
                  </button>
                )}
                {canEdit && (
                  <button type="button" disabled={busy} onClick={distillFromDone}>
                    <Sparkles size={14} /> 一键沉淀为可共享 SKILL
                  </button>
                )}
                <button
                  type="button"
                  onClick={() => {
                    setDoneJob(null)
                    setPreview(null)
                    setStep(1)
                  }}
                >
                  发起新的加工任务
                </button>
              </div>
            </section>
          )}
        </div>
      )}
    </div>
  )
}

function QualityBar({
  label,
  before,
  after,
  k,
}: {
  label: string
  before: QualityScoreCard
  after: QualityScoreCard
  k: 'completeness' | 'uniqueness' | 'standardization' | 'multimodal_validity'
}) {
  const b = before[k] ?? 0
  const a = after[k] ?? 0
  return (
    <div className="dimBarRow">
      <span>{label}</span>
      <div className="dimBarTrack">
        <div className="dimBarFill" style={{ width: `${Math.min(100, Math.max(0, a))}%` }} />
      </div>
      <small>{b} → <b>{a}</b></small>
    </div>
  )
}

function StepParamEditor({
  step,
  onChange,
}: {
  step: EtlStep
  onChange: (key: string, value: unknown) => void
}) {
  const p = step.params || {}
  switch (step.op) {
    case 'clean_text':
      return (
        <div className="paramGrid">
          <label className="checkLine"><input type="checkbox" checked={p.trim !== false} onChange={(e) => onChange('trim', e.target.checked)} /><span>去除首尾空白</span></label>
          <label className="checkLine"><input type="checkbox" checked={p.collapse_whitespace !== false} onChange={(e) => onChange('collapse_whitespace', e.target.checked)} /><span>折叠连续空格</span></label>
          <label className="checkLine"><input type="checkbox" checked={p.normalize_null_tokens !== false} onChange={(e) => onChange('normalize_null_tokens', e.target.checked)} /><span>统一 N/A/null 占位符</span></label>
        </div>
      )
    case 'filter_rows':
      return (
        <div className="paramBlock">
          <label className="checkLine"><input type="checkbox" checked={p.drop_empty_rows !== false} onChange={(e) => onChange('drop_empty_rows', e.target.checked)} /><span>过滤全空行</span></label>
          <div className="paramGrid">
            <label>条件字段（可选）<input value={String(p.field || '')} onChange={(e) => onChange('field', e.target.value)} placeholder="留空仅过滤空行" /></label>
            <label>运算符<select value={String(p.op || 'not_null')} onChange={(e) => onChange('op', e.target.value)}>
              <option value="not_null">非空</option><option value="is_null">为空</option><option value="eq">等于</option><option value="neq">不等于</option><option value="contains">包含</option><option value="gt">&gt;</option><option value="gte">&gt;=</option><option value="lt">&lt;</option><option value="lte">&lt;=</option>
            </select></label>
            <label>比较值<input value={String(p.value || '')} onChange={(e) => onChange('value', e.target.value)} /></label>
          </div>
        </div>
      )
    case 'deduplicate':
      return (
        <div className="paramGrid cols2">
          <label>去重键（逗号分隔，留空按整行/哈希）<input value={Array.isArray(p.keys) ? p.keys.join(',') : String(p.keys || '')} onChange={(e) => onChange('keys', e.target.value.split(',').map((x) => x.trim()).filter(Boolean))} placeholder="如 subject_id 或 sha256" /></label>
          <label>保留策略<select value={String(p.keep || 'first')} onChange={(e) => onChange('keep', e.target.value)}><option value="first">保留首条</option><option value="last">保留末条</option></select></label>
        </div>
      )
    case 'fill_missing':
      return (
        <div className="paramGrid">
          <label>填充策略<select value={String(p.strategy || 'mode')} onChange={(e) => onChange('strategy', e.target.value)}><option value="mode">众数填充</option><option value="mean">均值填充</option><option value="none">仅默认值</option></select></label>
          <label>限定字段（逗号分隔，留空为全部）<input value={Array.isArray(p.fields) ? p.fields.join(',') : ''} onChange={(e) => onChange('fields', e.target.value.split(',').map((x) => x.trim()).filter(Boolean))} /></label>
        </div>
      )
    case 'pii_mask':
      return (
        <div className="paramGrid">
          <label className="checkLine"><input type="checkbox" checked={p.mask_phone !== false} onChange={(e) => onChange('mask_phone', e.target.checked)} /><span>脱敏手机号</span></label>
          <label className="checkLine"><input type="checkbox" checked={p.mask_email !== false} onChange={(e) => onChange('mask_email', e.target.checked)} /><span>脱敏邮箱</span></label>
          <label className="checkLine"><input type="checkbox" checked={p.mask_id_card !== false} onChange={(e) => onChange('mask_id_card', e.target.checked)} /><span>脱敏身份证号</span></label>
          <label>指定字段（留空全扫描）<input value={Array.isArray(p.fields) ? p.fields.join(',') : ''} onChange={(e) => onChange('fields', e.target.value.split(',').map((x) => x.trim()).filter(Boolean))} /></label>
        </div>
      )
    case 'text_chunk_clean':
      return (
        <div className="paramGrid">
          <label>正文字段<input value={String(p.source_field || 'content')} onChange={(e) => onChange('source_field', e.target.value)} /></label>
          <label>切块字符数<input type="number" value={Number(p.chunk_size || 1000)} onChange={(e) => onChange('chunk_size', Number(e.target.value))} /></label>
          <label>重叠字符<input type="number" value={Number(p.overlap || 100)} onChange={(e) => onChange('overlap', Number(e.target.value))} /></label>
          <label>最小长度<input type="number" value={Number(p.min_length || 20)} onChange={(e) => onChange('min_length', Number(e.target.value))} /></label>
        </div>
      )
    case 'llm_extract_tag':
      return (
        <div className="paramGrid">
          <label>源文本字段<input value={String(p.source_field || 'content')} onChange={(e) => onChange('source_field', e.target.value)} /></label>
          <label>输出标签字段<input value={String(p.target_tag_field || 'ai_tags')} onChange={(e) => onChange('target_tag_field', e.target.value)} /></label>
          <label style={{ gridColumn: '1 / -1' }}>AI 打标指令<input value={String(p.instruction || '')} onChange={(e) => onChange('instruction', e.target.value)} /></label>
        </div>
      )
    case 'image_quality_filter':
      return (
        <div className="paramGrid">
          <label>最小宽度 (px)<input type="number" value={Number(p.min_width || 128)} onChange={(e) => onChange('min_width', Number(e.target.value))} /></label>
          <label>最小高度 (px)<input type="number" value={Number(p.min_height || 128)} onChange={(e) => onChange('min_height', Number(e.target.value))} /></label>
          <label>最大长宽比<input type="number" step="0.5" value={Number(p.max_aspect_ratio || 4)} onChange={(e) => onChange('max_aspect_ratio', Number(e.target.value))} /></label>
          <label className="checkLine"><input type="checkbox" checked={p.drop_corrupted !== false} onChange={(e) => onChange('drop_corrupted', e.target.checked)} /><span>剔除损坏图像</span></label>
        </div>
      )
    case 'audio_video_filter':
      return (
        <div className="paramGrid">
          <label>最小时长 (s)<input type="number" step="0.1" value={Number(p.min_duration_sec || 0.5)} onChange={(e) => onChange('min_duration_sec', Number(e.target.value))} /></label>
          <label>最大时长 (s)<input type="number" value={Number(p.max_duration_sec || 3600)} onChange={(e) => onChange('max_duration_sec', Number(e.target.value))} /></label>
          <label>最小采样率 (Hz)<input type="number" value={Number(p.min_sample_rate || 8000)} onChange={(e) => onChange('min_sample_rate', Number(e.target.value))} /></label>
        </div>
      )
    case 'multimodal_align':
      return (
        <div className="paramGrid">
          <label>对齐键字段<input value={String(p.join_key || 'sample_id')} onChange={(e) => onChange('join_key', e.target.value)} /></label>
          <label className="checkLine"><input type="checkbox" checked={p.fallback_by_stem !== false} onChange={(e) => onChange('fallback_by_stem', e.target.checked)} /><span>按文件名主干兜底</span></label>
          <label className="checkLine"><input type="checkbox" checked={p.keep_unmatched !== false} onChange={(e) => onChange('keep_unmatched', e.target.checked)} /><span>保留未匹配资产</span></label>
        </div>
      )
    case 'mdm_entity_merge':
      return (
        <div className="paramGrid">
          <label>实体主键字段<input value={String(p.entity_key_field || 'subject_id')} onChange={(e) => onChange('entity_key_field', e.target.value)} /></label>
          <label>冲突消解策略<select value={String(p.conflict_strategy || 'latest_non_null')} onChange={(e) => onChange('conflict_strategy', e.target.value)}><option value="latest_non_null">后入非空优先</option><option value="first_non_null">先入非空优先</option><option value="most_complete">记录最完整优先</option></select></label>
          <label>主键大小写归一化<select value={String(p.normalize_case || 'upper')} onChange={(e) => onChange('normalize_case', e.target.value)}><option value="upper">大写</option><option value="lower">小写</option><option value="none">不转换</option></select></label>
        </div>
      )
    case 'derive_field':
      return (
        <div className="paramGrid">
          <label>目标新字段<input value={String(p.target_field || 'derived_value')} onChange={(e) => onChange('target_field', e.target.value)} /></label>
          <label>源字段<input value={String(p.source_field || '')} onChange={(e) => onChange('source_field', e.target.value)} /></label>
          <label>转换方式<select value={String(p.transform || 'upper')} onChange={(e) => onChange('transform', e.target.value)}><option value="upper">转大写</option><option value="lower">转小写</option><option value="length">字符长度</option><option value="word_count">词数统计</option><option value="template">模板拼接</option></select></label>
          {p.transform === 'template' && <label>模板<input value={String(p.template || '')} onChange={(e) => onChange('template', e.target.value)} placeholder="如 {cohort}-{subject_id}" /></label>}
        </div>
      )
    case 'rename_align': {
      const mapObj = (p.mappings as Record<string, string>) || {}
      const text = Object.entries(mapObj).map(([k, v]) => `${k}=${v}`).join(', ')
      return (
        <div className="paramGrid">
          <label style={{ gridColumn: '1 / -1' }}>列名映射（格式：原名=标准名，逗号分隔）
            <input
              value={text}
              placeholder="如 participant_id=subject_id, gender=sex"
              onChange={(e) => {
                const next: Record<string, string> = {}
                e.target.value.split(/[,，]/).forEach((pair) => {
                  const [k, v] = pair.split('=')
                  if (k?.trim() && v?.trim()) next[k.trim()] = v.trim()
                })
                onChange('mappings', next)
              }}
            />
          </label>
        </div>
      )
    }
    case 'dict_normalize': {
      const mapObj = (p.field_dicts as Record<string, string>) || {}
      const text = Object.entries(mapObj).map(([k, v]) => `${k}=${v}`).join(', ')
      return (
        <div className="paramGrid">
          <label style={{ gridColumn: '1 / -1' }}>字段-字典映射（格式：字段=字典编码，逗号分隔）
            <input
              value={text}
              placeholder="如 category=ds_category, modality=ds_modality"
              onChange={(e) => {
                const next: Record<string, string> = {}
                e.target.value.split(/[,，]/).forEach((pair) => {
                  const [k, v] = pair.split('=')
                  if (k?.trim() && v?.trim()) next[k.trim()] = v.trim()
                })
                onChange('field_dicts', next)
              }}
            />
          </label>
        </div>
      )
    }
    default:
      return null
  }
}
