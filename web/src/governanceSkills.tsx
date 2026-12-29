import { FormEvent, useEffect, useState } from 'react'
import { Copy, Download, Eye, Play, Plus, Trash2 } from 'lucide-react'
import { api, GovernanceProvider, GovernanceSkill, modalityLabels, PageResponse } from './api'
import { RichMarkdown } from './datasetIntro'
import { Modal, Pagination } from './shared'

const modeLabels: Record<string, string> = {
  DERIVED_DATASET: '派生数据集',
  MASTER_DATA: '主题主数据',
  BOTH: '通用（双模式）',
}

export function GovernanceSkillsPanel({
  workspaceId,
  canEdit,
  providers,
  onUseSkill,
  onTotalChange,
}: {
  workspaceId: number
  canEdit: boolean
  providers: GovernanceProvider[]
  onUseSkill: (skill: GovernanceSkill) => void
  onTotalChange?: (total: number) => void
}) {
  const [skills, setSkills] = useState<GovernanceSkill[]>([])
  const [total, setTotal] = useState(0)
  const [page, setPage] = useState(1)
  const [pageSize, setPageSize] = useState(12)
  const [search, setSearch] = useState('')
  const [modeFilter, setModeFilter] = useState('')
  const [scopeFilter, setScopeFilter] = useState('all')
  const [viewing, setViewing] = useState<GovernanceSkill | null>(null)
  const [editing, setEditing] = useState<GovernanceSkill | 'new' | null>(null)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')

  async function loadSkills(overridePage?: number, overrideSize?: number) {
    setError('')
    try {
      const q = new URLSearchParams({
        q: search,
        mode: modeFilter,
        scope: scopeFilter,
        page: String(overridePage ?? page),
        page_size: String(overrideSize ?? pageSize),
      })
      const res = await api<PageResponse<GovernanceSkill>>(`/workspaces/${workspaceId}/ai/skills?${q}`)
      setSkills(res.items)
      setTotal(res.total)
      if (!search.trim() && !modeFilter && scopeFilter === 'all') onTotalChange?.(res.total)
      if (res.page !== (overridePage ?? page)) setPage(res.page)
    } catch (e) {
      setError((e as Error).message)
    }
  }

  useEffect(() => {
    setPage(1)
  }, [workspaceId, modeFilter, scopeFilter])

  useEffect(() => {
    loadSkills()
  }, [workspaceId, modeFilter, scopeFilter, page, pageSize])

  async function doAction(path: string, method: string, okMsg: string, body?: unknown) {
    setError('')
    setNotice('')
    try {
      await api(path, method, body)
      setNotice(okMsg)
      await loadSkills()
    } catch (e) {
      setError((e as Error).message)
    }
  }

  async function exportSkill(s: GovernanceSkill) {
    setError('')
    try {
      const blob = await api<Blob>(`/workspaces/${workspaceId}/ai/skills/${s.id}/export`, 'GET', undefined, { raw: true })
      const a = document.createElement('a')
      a.href = URL.createObjectURL(blob)
      a.download = `${s.code}-SKILL.md`
      a.click()
      setTimeout(() => URL.revokeObjectURL(a.href), 5000)
    } catch (e) {
      setError((e as Error).message)
    }
  }

  return (
    <div className="pageStack">
      {error && <p className="error">{error}</p>}
      {notice && <p className="callout">{notice}</p>}

      <div className="toolbar">
        <div className="searchBox">
          <input
            aria-label="搜索治理 SKILL"
            type="search"
            placeholder="搜索技能名称、编码、简介或标签"
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter') {
                setPage(1)
                loadSkills(1)
              }
            }}
          />
        </div>
        <select aria-label="适用模式筛选" value={modeFilter} onChange={(e) => setModeFilter(e.target.value)}>
          <option value="">全部适用模式</option>
          <option value="DERIVED_DATASET">派生数据集</option>
          <option value="MASTER_DATA">主题主数据</option>
          <option value="BOTH">通用（双模式）</option>
        </select>
        <select aria-label="共享范围筛选" value={scopeFilter} onChange={(e) => setScopeFilter(e.target.value)}>
          <option value="all">全部可见技能</option>
          <option value="platform">平台共享技能</option>
          <option value="workspace">当前工作区技能</option>
        </select>
        <button onClick={() => { setPage(1); loadSkills(1) }}>搜索</button>
        {canEdit && (
          <button className="primary" onClick={() => setEditing('new')}>
            <Plus size={15} /> 新建治理 SKILL
          </button>
        )}
      </div>

      {skills.length ? (
        <>
          <div className="skillGrid">
          {skills.map((s) => (
            <div className="card skillCard" key={s.id}>
              <div className="skillCardHead">
                <div>
                  <div className="inline">
                    <b>{s.name}</b>
                    <span className="pill neutral">v{s.version}</span>
                  </div>
                  <small><code>{s.code}</code> · {s.category}</small>
                </div>
                <div className="inline">
                  <span className={`pill ${s.visibility === 'PLATFORM' ? 'mint' : 'neutral'}`}>
                    {s.visibility === 'PLATFORM' ? '平台共享' : '工作区'}
                  </span>
                  <span className={`pill ${s.state === 'PUBLISHED' ? 'mint' : s.state === 'DRAFT' ? 'amber' : 'rose'}`}>
                    {s.state === 'PUBLISHED' ? '已发布' : s.state === 'DRAFT' ? '草稿' : '已停用'}
                  </span>
                </div>
              </div>
              <p className="skillSummary">{s.summary || '暂无简介'}</p>
              <div className="tagChipRow">
                <span className={`kindBadge ${s.applicable_mode === 'MASTER_DATA' ? 'MASTER_DATA' : s.applicable_mode === 'DERIVED_DATASET' ? 'DERIVED' : 'RAW'}`} style={{ marginLeft: 0 }}>
                  {modeLabels[s.applicable_mode] || s.applicable_mode}
                </span>
                <span className="metaPill">引擎: {s.recommended_provider}</span>
                <span className="metaPill">复用 {s.usage_count} 次</span>
                {(s.etl_steps_template || []).length > 0 && (
                  <span className="metaPill cat">ETL {(s.etl_steps_template || []).length} 步</span>
                )}
                {(s.supported_modalities || []).map((m) => (
                  <span key={m} className={`modalityBadge mod-${m}`}>{modalityLabels[m] || m}</span>
                ))}
                {(s.tags || '').split(/[,，]/).map((t) => t.trim()).filter(Boolean).map((t) => (
                  <span key={t} className="tagBadge">{t}</span>
                ))}
              </div>
              <div className="skillActions">
                {canEdit && s.state === 'PUBLISHED' && (
                  <button className="primary compactBtn" onClick={() => onUseSkill(s)}>
                    <Play size={13} /> 用于治理
                  </button>
                )}
                <button className="compactBtn" onClick={() => setViewing(s)}>
                  <Eye size={13} /> 详情
                </button>
                <button className="compactBtn" onClick={() => exportSkill(s)}>
                  <Download size={13} /> 导出 SKILL.md
                </button>
                {canEdit && (
                  <button
                    className="compactBtn"
                    onClick={() => doAction(`/workspaces/${workspaceId}/ai/skills/${s.id}/clone`, 'POST', `已复制「${s.name}」到当前工作区草稿`, {})}
                  >
                    <Copy size={13} /> 复制定制
                  </button>
                )}
                {canEdit && s.is_owner_workspace && (
                  <>
                    <button className="compactBtn" onClick={() => setEditing(s)}>编辑</button>
                    {s.state !== 'PUBLISHED' && (
                      <button
                        className="compactBtn"
                        onClick={() => doAction(`/workspaces/${workspaceId}/ai/skills/${s.id}/publish`, 'POST', `已发布技能 ${s.code}`)}
                      >
                        发布
                      </button>
                    )}
                    {s.state === 'PUBLISHED' && (
                      <button
                        className="compactBtn"
                        onClick={() => doAction(`/workspaces/${workspaceId}/ai/skills/${s.id}/deprecate`, 'POST', `已停用技能 ${s.code}`)}
                      >
                        停用
                      </button>
                    )}
                    {s.state !== 'PUBLISHED' && (
                      <button
                        className="icon"
                        aria-label="删除 SKILL"
                        onClick={() => confirm(`确认删除技能 ${s.name}？`) && doAction(`/workspaces/${workspaceId}/ai/skills/${s.id}`, 'DELETE', `已删除技能 ${s.code}`)}
                      >
                        <Trash2 size={14} />
                      </button>
                    )}
                  </>
                )}
              </div>
            </div>
          ))}
          </div>
          <div className="card paginationCard">
            <Pagination
              page={page}
              pageSize={pageSize}
              total={total}
              unit="个技能"
              pageSizeOptions={[6, 12, 24]}
              onChange={(nextPage, nextSize) => {
                setPage(nextSize !== pageSize ? 1 : nextPage)
                setPageSize(nextSize)
              }}
            />
          </div>
        </>
      ) : (
        <div className="card blank">
          <b>暂无匹配的治理 SKILL</b>
          <span>可将常见的数据清洗、对齐与主数据建模流程沉淀为可共享 SKILL。</span>
        </div>
      )}

      {viewing && (
        <Modal title={`SKILL 详情 · ${viewing.name}`} close={() => setViewing(null)} wide>
          <div className="inline" style={{ marginBottom: 12 }}>
            <code>{viewing.code}</code>
            <span className="pill neutral">v{viewing.version}</span>
            <span className="pill mint">{viewing.visibility === 'PLATFORM' ? '平台共享' : '工作区私有'}</span>
            <span className="metaPill">{modeLabels[viewing.applicable_mode]}</span>
            <span className="metaPill">来源工作区: {viewing.workspace_name || viewing.workspace_code}</span>
          </div>
          <RichMarkdown content={viewing.skill_md || '# 暂无正文'} />
          <h3 style={{ marginTop: 18, marginBottom: 8, fontSize: 14 }}>预设参数模板 (`pipeline_template`)</h3>
          <pre className="cmdBlock">{JSON.stringify(viewing.pipeline_template || {}, null, 2)}</pre>
          {(viewing.etl_steps_template || []).length > 0 && (
            <>
              <h3 style={{ marginTop: 18, marginBottom: 8, fontSize: 14 }}>预设多模态 ETL 加工步骤 (`etl_steps_template`)</h3>
              <pre className="cmdBlock">{JSON.stringify(viewing.etl_steps_template, null, 2)}</pre>
            </>
          )}
          <footer>
            <button onClick={() => exportSkill(viewing)}>
              <Download size={14} /> 导出 SKILL.md
            </button>
            <button className="primary" onClick={() => setViewing(null)}>关闭</button>
          </footer>
        </Modal>
      )}

      {editing && (
        <SkillEditorModal
          workspaceId={workspaceId}
          skill={editing === 'new' ? undefined : editing}
          providers={providers}
          close={() => setEditing(null)}
          saved={(s) => {
            setEditing(null)
            setNotice(`已保存治理技能 ${s.code} (v${s.version})`)
            loadSkills()
          }}
        />
      )}
    </div>
  )
}

function SkillEditorModal({
  workspaceId,
  skill,
  providers,
  close,
  saved,
}: {
  workspaceId: number
  skill?: GovernanceSkill
  providers: GovernanceProvider[]
  close: () => void
  saved: (s: GovernanceSkill) => void
}) {
  const [name, setName] = useState(skill?.name || '')
  const [code, setCode] = useState(skill?.code || '')
  const [category, setCategory] = useState(skill?.category || '数据清洗')
  const [mode, setMode] = useState<GovernanceSkill['applicable_mode']>(skill?.applicable_mode || 'BOTH')
  const [visibility, setVisibility] = useState<GovernanceSkill['visibility']>(skill?.visibility || 'WORKSPACE')
  const [recProvider, setRecProvider] = useState(skill?.recommended_provider || 'llm_ai_agent')
  const [tags, setTags] = useState(skill?.tags || '')
  const [summary, setSummary] = useState(skill?.summary || '')
  const [skillMd, setSkillMd] = useState(
    skill?.skill_md || '# 治理技能说明\n\n## 适用场景\n- \n\n## 治理流程\n1. \n2. \n',
  )
  const [tplText, setTplText] = useState(JSON.stringify(skill?.pipeline_template || { drop_empty_rows: true, trim_whitespace: true }, null, 2))
  const [publishNow, setPublishNow] = useState(!skill)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')

  async function submit(e: FormEvent) {
    e.preventDefault()
    setError('')
    let parsedTpl: Record<string, unknown> = {}
    try {
      parsedTpl = JSON.parse(tplText || '{}')
    } catch {
      setError('预设参数模板 JSON 格式无效')
      return
    }
    setBusy(true)
    try {
      const payload = {
        name,
        code,
        category,
        applicable_mode: mode,
        visibility,
        recommended_provider: recProvider,
        tags,
        summary,
        skill_md: skillMd,
        pipeline_template: parsedTpl,
        publish_now: publishNow,
      }
      const res = skill
        ? await api<GovernanceSkill>(`/workspaces/${workspaceId}/ai/skills/${skill.id}`, 'PUT', payload)
        : await api<GovernanceSkill>(`/workspaces/${workspaceId}/ai/skills`, 'POST', payload)
      saved(res)
    } catch (err) {
      setError((err as Error).message)
      setBusy(false)
    }
  }

  return (
    <Modal title={skill ? `编辑治理 SKILL · ${skill.code}` : '新建 AI 数据治理 SKILL'} close={close} wide>
      <form onSubmit={submit}>
        <div className="pair">
          <label>
            技能名称 *
            <input required value={name} onChange={(e) => setName(e.target.value)} placeholder="如 多中心临床表型对齐治理" />
          </label>
          <label>
            技能编码 *（小写字母/数字/短横线）
            <input required disabled={!!skill} value={code} onChange={(e) => setCode(e.target.value)} placeholder="如 clinical-harmonize" />
          </label>
        </div>
        <div className="pair">
          <label>
            技能分类
            <select value={category} onChange={(e) => setCategory(e.target.value)}>
              <option value="数据清洗">数据清洗</option>
              <option value="主数据建模">主数据建模</option>
              <option value="质量修复">质量修复</option>
              <option value="多模态对齐">多模态对齐</option>
              <option value="通用治理">通用治理</option>
            </select>
          </label>
          <label>
            适用治理模式
            <select value={mode} onChange={(e) => setMode(e.target.value as GovernanceSkill['applicable_mode'])}>
              <option value="BOTH">通用（派生 + 主数据）</option>
              <option value="DERIVED_DATASET">模式一：派生数据集</option>
              <option value="MASTER_DATA">模式二：主题主数据集</option>
            </select>
          </label>
        </div>
        <div className="pair">
          <label>
            共享范围
            <select value={visibility} onChange={(e) => setVisibility(e.target.value as GovernanceSkill['visibility'])}>
              <option value="WORKSPACE">仅当前工作区</option>
              <option value="PLATFORM">平台共享（发布后全工作区可复用）</option>
            </select>
          </label>
          <label>
            推荐治理引擎
            <select value={recProvider} onChange={(e) => setRecProvider(e.target.value)}>
              {providers.map((p) => <option key={p.key} value={p.key}>{p.display_name} ({p.key})</option>)}
            </select>
          </label>
        </div>
        <div className="pair">
          <label>
            标签（逗号分隔）
            <input value={tags} onChange={(e) => setTags(e.target.value)} placeholder="如 数据清洗,临床队列,MDM" />
          </label>
          <label>
            一句话简介
            <input value={summary} onChange={(e) => setSummary(e.target.value)} placeholder="说明本技能解决的治理痛点" />
          </label>
        </div>
        <div className="fieldBlock">
          <span className="fieldLabel">技能规范文档 (`SKILL.md` 正文，供人类与 AI Agent 共同阅读)</span>
          <div className="mdSplit">
            <textarea aria-label="SKILL Markdown 编辑器" rows={10} className="mdTextarea" value={skillMd} onChange={(e) => setSkillMd(e.target.value)} />
            <div className="mdPreviewPane"><RichMarkdown content={skillMd} /></div>
          </div>
        </div>
        <label>
          预设治理参数模板 (`pipeline_template` JSON)
          <textarea rows={4} className="mdTextarea" value={tplText} onChange={(e) => setTplText(e.target.value)} />
        </label>
        {!skill && (
          <label className="checkLine">
            <input type="checkbox" checked={publishNow} onChange={(e) => setPublishNow(e.target.checked)} />
            <span>创建后立即发布</span>
          </label>
        )}
        {error && <p className="error">{error}</p>}
        <footer>
          <button type="button" onClick={close}>取消</button>
          <button className="primary" disabled={busy}>{busy ? '保存中…' : '保存 SKILL'}</button>
        </footer>
      </form>
    </Modal>
  )
}
