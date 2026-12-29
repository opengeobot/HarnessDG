import { ReactNode, useEffect, useMemo, useState } from 'react'
import {
  BookOpen,
  Check,
  Copy,
  FileText,
  FolderTree,
  GitFork,
  Pencil,
  Quote,
  Sparkles,
  Table2,
  Terminal,
} from 'lucide-react'
import {
  api,
  Asset,
  Batch,
  Card,
  date,
  datasetKindLabels,
  DatasetProfile,
  GenerateReadmeResult,
  LineageInfo,
  RevisionSummary,
  size,
  Workspace,
} from './api'

export async function copyText(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text)
      return true
    }
  } catch {
    // Fallback below for HTTP LAN origins
  }
  try {
    const ta = document.createElement('textarea')
    ta.value = text
    ta.setAttribute('readonly', '')
    ta.style.position = 'fixed'
    ta.style.top = '-9999px'
    ta.style.left = '-9999px'
    document.body.appendChild(ta)
    ta.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(ta)
    return ok
  } catch {
    return false
  }
}

export function CopyButton({
  text,
  label = '复制',
  compact = false,
  className = '',
}: {
  text: string
  label?: string
  compact?: boolean
  className?: string
}) {
  const [copied, setCopied] = useState(false)

  async function onCopy() {
    const ok = await copyText(text)
    if (ok) {
      setCopied(true)
      window.setTimeout(() => setCopied(false), 1500)
    }
  }

  return (
    <button
      type="button"
      className={`copyBtn ${compact ? 'compactBtn' : ''} ${className}`.trim()}
      onClick={onCopy}
      title={copied ? '已复制到剪贴板' : label}
      aria-label={copied ? '已复制' : label}
    >
      {copied ? <Check size={13} /> : <Copy size={13} />}
      <span>{copied ? '已复制' : label}</span>
    </button>
  )
}

export type TocHeading = { id: string; level: number; text: string }

function cleanHeadingText(raw: string): string {
  return raw
    .replace(/\[([^\]]+)\]\(([^)]+)\)/g, '$1')
    .replace(/`([^`]+)`/g, '$1')
    .replace(/\*\*([^*]+)\*\*/g, '$1')
    .replace(/\*([^*]+)\*/g, '$1')
    .replace(/~~([^~]+)~~/g, '$1')
    .trim()
}

export function extractHeadings(content: string): TocHeading[] {
  if (!content.trim()) return []
  const lines = content.replace(/\r\n/g, '\n').split('\n')
  const items: TocHeading[] = []
  let inFence = false
  let idx = 0
  for (const line of lines) {
    if (line.trim().startsWith('```')) {
      inFence = !inFence
      continue
    }
    if (inFence) continue
    const m = line.match(/^(#{1,3})\s+(.+?)\s*#*\s*$/)
    if (m) {
      items.push({ id: `md-h-${idx++}`, level: m[1].length, text: cleanHeadingText(m[2]) })
    }
  }
  return items
}

function isSafeUrl(url: string): boolean {
  const u = url.trim()
  return (
    u.startsWith('https://') ||
    u.startsWith('http://') ||
    u.startsWith('/') ||
    u.startsWith('#')
  )
}

function isSafeImageUrl(url: string): boolean {
  const u = url.trim()
  return u.startsWith('https://') || u.startsWith('http://') || u.startsWith('/api/')
}

function renderInline(text: string, keyPrefix = 'inl'): ReactNode[] {
  const nodes: ReactNode[] = []
  const pattern = /(`[^`]+`|\[[^\]]+\]\([^)]+\)|\*\*[^*]+\*\*|~~[^~]+~~|\*[^*\n]+\*)/g
  let last = 0
  let match: RegExpExecArray | null
  let k = 0
  while ((match = pattern.exec(text)) !== null) {
    if (match.index > last) {
      nodes.push(text.slice(last, match.index))
    }
    const token = match[0]
    if (token.startsWith('`') && token.endsWith('`')) {
      nodes.push(<code key={`${keyPrefix}-${k++}`}>{token.slice(1, -1)}</code>)
    } else if (token.startsWith('[')) {
      const lm = token.match(/^\[([^\]]+)\]\(([^)]+)\)$/)
      if (lm && isSafeUrl(lm[2])) {
        const external = lm[2].startsWith('http://') || lm[2].startsWith('https://')
        nodes.push(
          <a
            key={`${keyPrefix}-${k++}`}
            href={lm[2].trim()}
            target={external ? '_blank' : undefined}
            rel={external ? 'noopener noreferrer' : undefined}
          >
            {lm[1]}
          </a>,
        )
      } else {
        nodes.push(token)
      }
    } else if (token.startsWith('**') && token.endsWith('**')) {
      nodes.push(<strong key={`${keyPrefix}-${k++}`}>{renderInline(token.slice(2, -2), `${keyPrefix}-b${k}`)}</strong>)
    } else if (token.startsWith('~~') && token.endsWith('~~')) {
      nodes.push(<del key={`${keyPrefix}-${k++}`}>{token.slice(2, -2)}</del>)
    } else if (token.startsWith('*') && token.endsWith('*')) {
      nodes.push(<em key={`${keyPrefix}-${k++}`}>{token.slice(1, -1)}</em>)
    }
    last = pattern.lastIndex
  }
  if (last < text.length) {
    nodes.push(text.slice(last))
  }
  return nodes
}

function splitTableRow(row: string): string[] {
  const trimmed = row.trim().replace(/^\|/, '').replace(/\|$/, '')
  return trimmed.split('|').map((c) => c.trim())
}

function isTableSeparator(line: string): boolean {
  const trimmed = line.trim()
  if (!trimmed.includes('|') || !trimmed.includes('-')) return false
  return splitTableRow(trimmed).every((cell) => /^:?-{2,}:?$/.test(cell))
}

export function RichMarkdown({ content }: { content: string }) {
  if (!content.trim()) {
    return <p className="muted">暂无自定义说明文档，可在编辑模式下套用 ModelScope 风格模板编写。</p>
  }
  const lines = content.replace(/\r\n/g, '\n').split('\n')
  const blocks: ReactNode[] = []
  let i = 0
  let headingIdx = 0

  while (i < lines.length) {
    const line = lines[i]
    const trimmed = line.trim()

    if (!trimmed) {
      i++
      continue
    }

    // Fenced code block
    if (trimmed.startsWith('```')) {
      const lang = trimmed.slice(3).trim() || 'text'
      const codeLines: string[] = []
      i++
      while (i < lines.length && !lines[i].trim().startsWith('```')) {
        codeLines.push(lines[i])
        i++
      }
      const code = codeLines.join('\n')
      blocks.push(
        <div className="mdCodeWrap" key={`code-${i}`}>
          <div className="mdCodeHead">
            <span>{lang}</span>
            <CopyButton text={code} label="复制代码" compact className="mdCopyBtn" />
          </div>
          <pre>
            <code>{code}</code>
          </pre>
        </div>,
      )
      i++
      continue
    }

    // Horizontal rule
    if (/^(-{3,}|\*{3,}|_{3,})$/.test(trimmed)) {
      blocks.push(<hr key={`hr-${i}`} />)
      i++
      continue
    }

    // GFM table
    if (line.includes('|') && i + 1 < lines.length && isTableSeparator(lines[i + 1])) {
      const header = splitTableRow(line)
      i += 2
      const rows: string[][] = []
      while (i < lines.length && lines[i].trim().startsWith('|')) {
        rows.push(splitTableRow(lines[i]))
        i++
      }
      blocks.push(
        <div className="scroll" key={`tbl-${i}`}>
          <table>
            <thead>
              <tr>
                {header.map((h, ci) => (
                  <th key={ci}>{renderInline(h, `th-${i}-${ci}`)}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {rows.map((r, ri) => (
                <tr key={ri}>
                  {header.map((_, ci) => (
                    <td key={ci}>{renderInline(r[ci] ?? '', `td-${i}-${ri}-${ci}`)}</td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>,
      )
      continue
    }

    // Headings
    const hm = line.match(/^(#{1,4})\s+(.+?)\s*#*\s*$/)
    if (hm) {
      const level = hm[1].length
      const contentNodes = renderInline(hm[2], `h-${i}`)
      if (level === 1) {
        blocks.push(<h1 id={`md-h-${headingIdx++}`} key={`h1-${i}`}>{contentNodes}</h1>)
      } else if (level === 2) {
        blocks.push(<h2 id={`md-h-${headingIdx++}`} key={`h2-${i}`}>{contentNodes}</h2>)
      } else if (level === 3) {
        blocks.push(<h3 id={`md-h-${headingIdx++}`} key={`h3-${i}`}>{contentNodes}</h3>)
      } else {
        blocks.push(<h4 key={`h4-${i}`}>{contentNodes}</h4>)
      }
      i++
      continue
    }

    // Blockquote
    if (trimmed.startsWith('>')) {
      const quoteLines: string[] = []
      while (i < lines.length && lines[i].trim().startsWith('>')) {
        quoteLines.push(lines[i].trim().replace(/^>\s?/, ''))
        i++
      }
      blocks.push(
        <blockquote className="mdQuote" key={`q-${i}`}>
          {quoteLines.map((ql, qi) => (
            <p key={qi}>{renderInline(ql, `q-${i}-${qi}`)}</p>
          ))}
        </blockquote>,
      )
      continue
    }

    // Standalone safe image
    const imgMatch = trimmed.match(/^!\[([^\]]*)\]\(([^)]+)\)$/)
    if (imgMatch && isSafeImageUrl(imgMatch[2])) {
      blocks.push(
        <figure className="mdFigure" key={`img-${i}`}>
          <img src={imgMatch[2].trim()} alt={imgMatch[1]} />
          {imgMatch[1] && <figcaption>{imgMatch[1]}</figcaption>}
        </figure>,
      )
      i++
      continue
    }

    // Unordered list
    if (/^[-*]\s+/.test(trimmed)) {
      const items: string[] = []
      while (i < lines.length && /^[-*]\s+/.test(lines[i].trim())) {
        items.push(lines[i].trim().replace(/^[-*]\s+/, ''))
        i++
      }
      blocks.push(
        <ul key={`ul-${i}`}>
          {items.map((it, idx) => (
            <li key={idx}>{renderInline(it, `ul-${i}-${idx}`)}</li>
          ))}
        </ul>,
      )
      continue
    }

    // Ordered list
    if (/^\d+\.\s+/.test(trimmed)) {
      const items: string[] = []
      while (i < lines.length && /^\d+\.\s+/.test(lines[i].trim())) {
        items.push(lines[i].trim().replace(/^\d+\.\s+/, ''))
        i++
      }
      blocks.push(
        <ol key={`ol-${i}`}>
          {items.map((it, idx) => (
            <li key={idx}>{renderInline(it, `ol-${i}-${idx}`)}</li>
          ))}
        </ol>,
      )
      continue
    }

    // Paragraph (combine contiguous normal lines)
    const paraLines: string[] = [line]
    i++
    while (
      i < lines.length &&
      lines[i].trim() &&
      !/^(#{1,4}\s|```|>|[-*]\s|\d+\.\s|!\[|-{3,}|\*{3,}|_{3,})/.test(lines[i].trim()) &&
      !(lines[i].includes('|') && i + 1 < lines.length && isTableSeparator(lines[i + 1]))
    ) {
      paraLines.push(lines[i])
      i++
    }
    blocks.push(
      <p key={`p-${i}`}>{renderInline(paraLines.join(' '), `p-${i}`)}</p>,
    )
  }

  return <div className="mdDoc">{blocks}</div>
}

export function buildBibtex(card: Card, workspace: Workspace): string {
  const year = card.updated_at ? new Date(card.updated_at).getFullYear() : new Date().getFullYear()
  const key = (card.slug || `dataset_${card.dataset_id}`).replace(/[^A-Za-z0-9_]/g, '_')
  return `@dataset{${key}_${year},
  title     = {${card.title}},
  author    = {${card.owner_name || 'HarnessDG Team'}},
  year      = {${year}},
  publisher = {HarnessDG · ${workspace.name}},
  version   = {v${card.number}},
  note      = {Dataset ID: ${card.slug}; License: ${card.license || 'Unspecified'}}
}`
}

type SubsetGroup = { key: string; subset: string; split: string; fileCount: number; bytes: number; rows: number }

function aggregateSubsetGroups(files: Asset[]): SubsetGroup[] {
  const map = new Map<string, SubsetGroup>()
  for (const f of files) {
    const key = `${f.subset} / ${f.split}`
    const cur = map.get(key) || { key, subset: f.subset, split: f.split, fileCount: 0, bytes: 0, rows: 0 }
    cur.fileCount += 1
    cur.bytes += f.bytes || 0
    cur.rows += f.row_count || 0
    map.set(key, cur)
  }
  return [...map.values()]
}

export function buildModelScopeTemplate(
  card: Pick<
    Card,
    | 'title'
    | 'slug'
    | 'summary'
    | 'dataset_kind'
    | 'modality'
    | 'category'
    | 'task'
    | 'source'
    | 'license'
    | 'owner_name'
    | 'number'
    | 'files'
    | 'bytes'
    | 'rows'
    | 'updated_at'
    | 'dataset_id'
  >,
  workspaceCode: string,
  workspaceName: string,
  files: Asset[] = [],
  profile?: DatasetProfile,
): string {
  const groups = aggregateSubsetGroups(files)
  const structureRows = groups.length
    ? groups
        .map((g) => `| \`${g.subset}\` | \`${g.split}\` | ${g.fileCount} | ${size(g.bytes)} | ${g.rows.toLocaleString()} |`)
        .join('\n')
    : '| `default` | `train` | — | — | — |'

  const profileRows = profile?.data_profile?.length
    ? profile.data_profile
        .map(
          (col) =>
            `| \`${col.column}\` | ${(col.null_rate * 100).toFixed(1)}% | ${col.distinct_count_sampled} | ${col.sample_values.slice(0, 3).join(', ').replace(/\|/g, '/') || '—'} |`,
        )
        .join('\n')
    : '| `sample_id` | 0.0% | — | 样本唯一标识 |\n| `label` | 0.0% | — | 标签或类别编码 |'

  const kindText = datasetKindLabels[card.dataset_kind || 'RAW'] || card.dataset_kind || '原始数据'
  const bibKey = (card.slug || `dataset_${card.dataset_id || 'new'}`).replace(/[^A-Za-z0-9_]/g, '_')
  const year = card.updated_at ? new Date(card.updated_at).getFullYear() : new Date().getFullYear()

  return `# ${card.title || '数据集名称'}

> ${card.summary || '请用一句话概括本数据集的研究目标、核心价值与适用场景。'}

## 一、数据集概述

本数据集（\`${card.slug || 'auto/slug'}\`）属于 **${kindText}**，主要模态为 **${card.modality || '表格'}**${card.category ? `，归属分类 **${card.category}**` : ''}，面向 **${card.task || '通用科学智能研究'}** 任务构建。

- **逻辑文件数**：${(card.files ?? files.length).toLocaleString()} 个（总容量 ${size(card.bytes ?? 0)}）
- **结构化记录**：${(card.rows ?? 0).toLocaleString()} 行
- **当前版本**：\`v${card.number || 1}\`
- **数据来源**：${card.source || '待补充'}

## 二、核心特点与适用场景

- **结构清晰、版本可追溯**：按 \`subset / split\` 显式组织，发布版本锁定摘要清单与规范快照。
- **AI for Science 友好**：支持直接通过 \`hdg ai profile\` 与结构化探索 API 检索样本分布。
- **典型应用场景**：适用于 ${card.task || '模型训练、基准评测与多模态对齐分析'}。

## 三、数据规模与目录结构

| 子集 (subset) | 分片 (split) | 文件数 | 容量 | 结构化行数 |
|---|---|---|---|---|
${structureRows}

## 四、字段与数据格式说明

| 字段名 | 空值率 | 采样唯一值 | 示例值 / 说明 |
|---|---|---|---|
${profileRows}

## 五、快速使用与 AI 探索

\`\`\`bash
# 固定版本拉取并校验 SHA-256
hdg pull ${card.slug || '<slug>'} --workspace ${workspaceCode} --version v${card.number || 1} --out ./data --resume
hdg verify ./data

# AI 探索画像与结构化检索
hdg ai profile ${card.slug || '<slug>'} --workspace ${workspaceCode} --json
\`\`\`

\`\`\`python
from harnessdg_sdk import HarnessDGClient

client = HarnessDGClient(base_url="http://127.0.0.1:52023")
profile = client.ai_profile(workspace_id=${card.dataset_id ? '/* wid */' : '1'}, dataset_id=${card.dataset_id || 1})
print(profile["manifest_summary"])
\`\`\`

## 六、数据来源与授权协议

- **来源说明**：${card.source || '请补充采集设备、实验批次或公开基准出处'}
- **授权条件**：${card.license || '请明确使用范围、引用要求与再分发限制'}

## 七、引用方式 (Citation)

\`\`\`bibtex
@dataset{${bibKey}_${year},
  title     = {${card.title || 'Dataset Title'}},
  author    = {${card.owner_name || 'HarnessDG Team'}},
  year      = {${year}},
  publisher = {HarnessDG · ${workspaceName}},
  version   = {v${card.number || 1}},
  note      = {Dataset ID: ${card.slug || 'auto/slug'}; License: ${card.license || 'Unspecified'}}
}
\`\`\`
`
}

export function DatasetIntroView({
  workspace,
  card,
  files,
  versions,
  batches,
  lineage,
  isDraft,
  isEditor,
  busy,
  initialEditReadme,
  initialAiGenerate,
  onOpenFile,
  onSwitchTab,
  onOpenSdk,
  onReload,
  onForkAndEditReadme,
  onForkAndAiGenerate,
  onSaveReadme,
}: {
  workspace: Workspace
  card: Card
  files: Asset[]
  versions: RevisionSummary[]
  batches: Batch[]
  lineage?: LineageInfo
  isDraft: boolean
  isEditor: boolean
  busy: boolean
  initialEditReadme: boolean
  initialAiGenerate: boolean
  onOpenFile: (f: Asset) => void
  onSwitchTab: (tab: 'files' | 'ai' | 'diff' | 'quality' | 'audit') => void
  onOpenSdk: () => void
  onReload: (did: number, rid?: number) => void
  onForkAndEditReadme: () => void
  onForkAndAiGenerate: () => void
  onSaveReadme: (readmeMd: string) => Promise<void>
}) {
  const [profile, setProfile] = useState<DatasetProfile>()
  const [readmeEdit, setReadmeEdit] = useState((initialEditReadme || initialAiGenerate) && isDraft)
  const [readmeDraft, setReadmeDraft] = useState(card.readme_md || '')
  const [editorMode, setEditorMode] = useState<'edit' | 'preview' | 'split'>('edit')
  const [usageTab, setUsageTab] = useState<'python' | 'cli' | 'api'>('python')
  const [saving, setSaving] = useState(false)
  const [aiGenLoading, setAiGenLoading] = useState(false)
  const [aiFocus, setAiFocus] = useState('')
  const [aiNotice, setAiNotice] = useState('')
  const [aiError, setAiError] = useState('')

  useEffect(() => {
    setReadmeDraft(card.readme_md || '')
  }, [card.id, card.readme_md])

  useEffect(() => {
    if (initialEditReadme && isDraft) {
      setReadmeDraft(card.readme_md || '')
      setReadmeEdit(true)
    }
  }, [initialEditReadme, isDraft, card.id])

  useEffect(() => {
    if (initialAiGenerate && isDraft) {
      triggerAiGenerate()
    }
  }, [initialAiGenerate, isDraft, card.id])

  async function triggerAiGenerate() {
    setAiGenLoading(true)
    setAiError('')
    setAiNotice('')
    setReadmeEdit(true)
    setEditorMode('split')
    try {
      const res = await api<GenerateReadmeResult>(
        `/workspaces/${workspace.id}/datasets/${card.dataset_id}/revisions/${card.id}/generate-readme`,
        'POST',
        { focus_prompt: aiFocus.trim() },
      )
      setReadmeDraft(res.readme_md)
      setAiNotice(
        res.llm_used
          ? `已由 AI 模型（${res.model}，耗时 ${res.latency_ms}ms）基于已上传数据自动生成说明，请人工核对调整后点击「保存说明文档」。`
          : `大模型暂不可用，已基于数据画像生成结构化草稿（${res.fallback_reason || '模板模式'}），请人工调整后保存。`,
      )
    } catch (e) {
      setAiError((e as Error).message)
    } finally {
      setAiGenLoading(false)
    }
  }

  useEffect(() => {
    if (card.archived || card.state === 'WITHDRAWN') {
      setProfile(undefined)
      return
    }
    let active = true
    api<DatasetProfile>(
      `/workspaces/${workspace.id}/ai/datasets/${card.dataset_id}/profile?revision_id=${card.id}`,
    )
      .then((res) => {
        if (active) setProfile(res)
      })
      .catch(() => {
        if (active) setProfile(undefined)
      })
    return () => {
      active = false
    }
  }, [workspace.id, card.dataset_id, card.id, card.archived, card.state])

  const subsetGroups = useMemo(() => aggregateSubsetGroups(files), [files])
  const totalBytes = files.reduce((s, f) => s + (f.bytes || 0), 0)
  const hasCustomReadme = Boolean(card.readme_md && card.readme_md.trim())
  const existingDraft = versions.find((v) => v.state === 'DRAFT')
  const bibtex = useMemo(() => buildBibtex(card, workspace), [card, workspace])
  const tagList = useMemo(
    () =>
      (card.tags || '')
        .split(/[,，]/)
        .map((t) => t.trim())
        .filter(Boolean),
    [card.tags],
  )

  const hasProfileSection =
    !card.archived &&
    card.state !== 'WITHDRAWN' &&
    Boolean(profile?.data_profile?.length || profile?.sample_rows?.length)

  const tocItems: TocHeading[] = useMemo(() => {
    const base: TocHeading[] = hasCustomReadme
      ? extractHeadings(card.readme_md || '')
      : [{ id: 'intro-overview', level: 2, text: '一、数据集概述' }]
    base.push({ id: 'intro-structure', level: 2, text: '数据规模与目录结构' })
    if (hasProfileSection) {
      base.push({ id: 'intro-preview', level: 2, text: '字段画像与数据样例' })
    }
    base.push({ id: 'intro-usage', level: 2, text: '快速使用与代码接入' })
    base.push({ id: 'intro-citation', level: 2, text: '数据来源、授权与引用' })
    return base
  }, [hasCustomReadme, card.readme_md, hasProfileSection])

  const origin = typeof window !== 'undefined' ? window.location.origin : 'http://127.0.0.1:52023'
  const snippets: Record<'python' | 'cli' | 'api', string> = {
    python: `from harnessdg_sdk import HarnessDGClient

client = HarnessDGClient(base_url="${origin}")
# 1. 获取数据集画像与列统计
profile = client.ai_profile(workspace_id=${workspace.id}, dataset_id=${card.dataset_id})
print(profile["manifest_summary"], profile["data_profile"][:5])

# 2. AI 友好结构化查询
rows = client.ai_query(
    workspace_id=${workspace.id},
    dataset_id=${card.dataset_id},
    revision_id=${card.id},
    limit=20,
)
print(rows["total_matched"], rows["rows"][:3])`,
    cli: `# 固定版本拉取（支持断点续传与 SHA-256 校验）
hdg pull ${card.slug} --workspace ${workspace.code} --version v${card.number} --out ./local/v${card.number} --resume
hdg verify ./local/v${card.number}

# AI 探索画像与结构化检索
hdg ai profile ${card.slug} --workspace ${workspace.code} --json
hdg ai query ${card.slug} --workspace ${workspace.code} --limit 20 --json`,
    api: `# 获取数据集画像（含列统计与前 5 条样例）
curl -sS "${origin}/api/v2/workspaces/${workspace.id}/ai/datasets/${card.dataset_id}/profile?revision_id=${card.id}"

# 执行结构化探索查询（过滤、检索、分组聚合）
curl -sS -X POST "${origin}/api/v2/workspaces/${workspace.id}/ai/datasets/${card.dataset_id}/query" \\
  -H "Content-Type: application/json" \\
  -d '{"revision_id": ${card.id}, "search": "", "filters": [], "limit": 20}'`,
  }

  const quickPullCmd = `hdg pull ${card.slug} --workspace ${workspace.code} --version v${card.number} --out ./local/v${card.number} --resume`

  function applyTemplate() {
    if (
      readmeDraft.trim() &&
      !confirm('当前编辑器已有内容，套用 ModelScope 风格模板将覆盖现有草稿内容，是否继续？')
    ) {
      return
    }
    setReadmeDraft(buildModelScopeTemplate(card, workspace.code, workspace.name, files, profile))
  }

  async function handleSave() {
    setSaving(true)
    try {
      await onSaveReadme(readmeDraft)
      setReadmeEdit(false)
    } finally {
      setSaving(false)
    }
  }

  const sampleCols = useMemo(() => {
    if (!profile?.sample_rows?.length) return []
    const set = new Set<string>()
    for (const r of profile.sample_rows) {
      Object.keys(r || {}).forEach((k) => set.add(k))
    }
    return [...set]
  }, [profile?.sample_rows])

  return (
    <div className="introLayout">
      <div className="introMain">
        {/* 1. Primary Dataset Introduction Card */}
        <section className="card introDocCard">
          <div className="cardHead">
            <strong>
              <BookOpen size={16} /> 数据集介绍
              <span className={`pill ${hasCustomReadme ? 'mint' : 'neutral'}`} style={{ marginLeft: 4 }}>
                {hasCustomReadme ? 'Markdown 说明文档' : '自动结构化介绍'}
              </span>
            </strong>
            {isDraft && !readmeEdit && (
              <div className="inline">
                <button
                  type="button"
                  className="primary compactBtn"
                  disabled={aiGenLoading || busy}
                  onClick={triggerAiGenerate}
                >
                  <Sparkles size={14} /> {aiGenLoading ? 'AI 生成中…' : 'AI 自动生成说明'}
                </button>
                <button
                  type="button"
                  className="compactBtn"
                  onClick={() => {
                    setReadmeDraft(card.readme_md || '')
                    setEditorMode('edit')
                    setAiNotice('')
                    setAiError('')
                    setReadmeEdit(true)
                  }}
                >
                  <Pencil size={14} /> 编辑说明文档
                </button>
              </div>
            )}
            {!isDraft && isEditor && !card.archived && card.state === 'PUBLISHED' && (
              existingDraft ? (
                <button
                  type="button"
                  className="compactBtn"
                  onClick={() => onReload(card.dataset_id, existingDraft.id)}
                >
                  前往草稿 v{existingDraft.number} 编辑说明
                </button>
              ) : (
                <div className="inline">
                  <button
                    type="button"
                    className="primary compactBtn"
                    disabled={busy}
                    onClick={onForkAndAiGenerate}
                  >
                    <Sparkles size={14} /> AI 自动生成说明
                  </button>
                  <button
                    type="button"
                    className="compactBtn"
                    disabled={busy}
                    onClick={onForkAndEditReadme}
                  >
                    <GitFork size={14} /> 派生新版本并编辑说明
                  </button>
                </div>
              )
            )}
          </div>

          <div className="introDocBody">
            {readmeEdit ? (
              <div>
                {aiNotice && <p className="callout" style={{ marginBottom: 10 }}>{aiNotice}</p>}
                {aiError && <p className="error" style={{ marginBottom: 10 }}>{aiError}</p>}
                <div className="mdEditorToolbar">
                  <div className="mdModeTabs">
                    {([
                      ['edit', '编辑源码'],
                      ['preview', '实时预览'],
                      ['split', '分屏对照'],
                    ] as const).map(([m, label]) => (
                      <button
                        key={m}
                        type="button"
                        className={editorMode === m ? 'active' : ''}
                        onClick={() => setEditorMode(m)}
                      >
                        {label}
                      </button>
                    ))}
                  </div>
                  <div className="inline">
                    <input
                      aria-label="AI 生成侧重点"
                      style={{ width: 220, padding: '4px 8px', fontSize: 12 }}
                      value={aiFocus}
                      onChange={(e) => setAiFocus(e.target.value)}
                      placeholder="可选：侧重字段含义/评测指标"
                    />
                    <button
                      type="button"
                      className="primary compactBtn"
                      disabled={aiGenLoading}
                      onClick={triggerAiGenerate}
                    >
                      <Sparkles size={14} /> {aiGenLoading ? 'AI 分析生成中…' : 'AI 生成/重写'}
                    </button>
                    <button type="button" className="compactBtn" onClick={applyTemplate}>
                      套用 ModelScope 风格模板
                    </button>
                    <small>{readmeDraft.length.toLocaleString()} / 64,000</small>
                  </div>
                </div>

                {editorMode === 'edit' && (
                  <textarea
                    aria-label="数据集说明文档编辑器"
                    rows={16}
                    className="mdTextarea"
                    value={readmeDraft}
                    onChange={(e) => setReadmeDraft(e.target.value)}
                    placeholder="# 数据集名称&#10;&#10;## 一、数据集概述&#10;..."
                  />
                )}
                {editorMode === 'preview' && (
                  <div className="mdPreviewPane">
                    <RichMarkdown content={readmeDraft} />
                  </div>
                )}
                {editorMode === 'split' && (
                  <div className="mdSplit">
                    <textarea
                      aria-label="数据集说明文档编辑器"
                      rows={16}
                      className="mdTextarea"
                      value={readmeDraft}
                      onChange={(e) => setReadmeDraft(e.target.value)}
                      placeholder="# 数据集名称&#10;&#10;## 一、数据集概述&#10;..."
                    />
                    <div className="mdPreviewPane">
                      <RichMarkdown content={readmeDraft} />
                    </div>
                  </div>
                )}

                <div className="btnRow" style={{ marginTop: 12, justifyContent: 'flex-end' }}>
                  <button type="button" disabled={saving} onClick={() => setReadmeEdit(false)}>
                    取消
                  </button>
                  <button type="button" className="primary" disabled={saving || busy} onClick={handleSave}>
                    {saving ? '保存中…' : '保存说明文档'}
                  </button>
                </div>
              </div>
            ) : hasCustomReadme ? (
              <RichMarkdown content={card.readme_md || ''} />
            ) : (
              <div>
                <div className="introAutoHint">
                  <Sparkles size={15} />
                  <span>
                    当前版本尚未编写自定义 Markdown 说明文档，以下内容由平台根据数据集卡片、清单与字段画像自动生成。
                    {isDraft
                      ? '点击右上角「编辑说明文档」可套用 ModelScope 风格模板自由编写。'
                      : isEditor && card.state === 'PUBLISHED' && !card.archived
                        ? '如需补充研究背景、标注规范或示例说明，可点击右上角派生新版本编辑。'
                        : ''}
                  </span>
                </div>
                <div className="mdDoc">
                  <h2 id="intro-overview">一、数据集概述</h2>
                  <p>{card.summary || '该数据集暂未填写详细简介，请参考右侧属性栏及下方数据规模与字段画像快速了解数据结构。'}</p>
                  <ul>
                    <li>
                      <strong>数据集标识与形态</strong>：<code>{card.slug}</code> ·{' '}
                      {datasetKindLabels[card.dataset_kind || 'RAW'] || card.dataset_kind || '原始数据'}
                      {card.master_domain ? `（主题域 ${card.master_domain} / 主键 ${card.entity_key_field || '—'}）` : ''}
                    </li>
                    <li>
                      <strong>分类与研究任务</strong>：{card.category || '未分类'} · {card.modality} ·{' '}
                      {card.task || '通用科研任务'}
                    </li>
                    <li>
                      <strong>数据规模与分片</strong>：共 {card.files.toLocaleString()} 个逻辑文件（{size(card.bytes)}），
                      含 {card.rows.toLocaleString()} 行结构化记录，分布于 {subsetGroups.length || 0} 个子集/分片。
                    </li>
                    <li>
                      <strong>版本与授权合规</strong>：当前查看 <code>v{card.number}</code>（gen {card.generation}），
                      来源「{card.source || '待补充'}」，授权协议「{card.license || '待补充'}」。
                    </li>
                  </ul>
                </div>
              </div>
            )}
          </div>
        </section>

        {/* 2. Data Scale & Directory Structure */}
        <section className="card pad" id="intro-structure">
          <div className="introSectionHead">
            <h2><FolderTree size={16} /> 数据规模与目录结构</h2>
            <button type="button" className="textLink inline" onClick={() => onSwitchTab('files')}>
              查看全部数据文件 ({files.length}) →
            </button>
          </div>
          {files.length > 0 ? (
            <>
              <div className="scroll">
                <table>
                  <thead>
                    <tr>
                      <th>子集 / 分片</th>
                      <th>文件数</th>
                      <th>数据量</th>
                      <th>结构化行</th>
                      <th>容量占比</th>
                    </tr>
                  </thead>
                  <tbody>
                    {subsetGroups.map((g) => {
                      const pct = totalBytes > 0 ? Math.round((g.bytes * 100) / totalBytes) : 0
                      return (
                        <tr key={g.key}>
                          <td><code>{g.subset}</code> / <code>{g.split}</code></td>
                          <td>{g.fileCount}</td>
                          <td>{size(g.bytes)}</td>
                          <td>{g.rows.toLocaleString()}</td>
                          <td style={{ minWidth: 140 }}>
                            <div className="splitBarRow">
                              <div className="splitBarTrack">
                                <div className="splitBarFill" style={{ width: `${Math.max(pct, g.bytes > 0 ? 4 : 0)}%` }} />
                              </div>
                              <small>{pct}%</small>
                            </div>
                          </td>
                        </tr>
                      )
                    })}
                  </tbody>
                </table>
              </div>

              <div className="scroll" style={{ marginTop: 14 }}>
                <table className="filetable">
                  <thead>
                    <tr>
                      <th>代表文件（点击预览）</th>
                      <th>子集 / 分片</th>
                      <th>大小</th>
                      <th>结构化行</th>
                    </tr>
                  </thead>
                  <tbody>
                    {files.slice(0, 8).map((f) => (
                      <tr key={f.entry_id}>
                        <td>
                          <button
                            type="button"
                            className="textLink inline"
                            disabled={card.archived || card.state === 'WITHDRAWN'}
                            onClick={() => onOpenFile(f)}
                          >
                            <FileText size={14} /> {f.path}
                          </button>
                        </td>
                        <td>{f.subset} / {f.split}</td>
                        <td>{size(f.bytes)}</td>
                        <td>{f.row_count || '—'}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              {files.length > 8 && (
                <p className="muted" style={{ marginTop: 8 }}>
                  已展示前 8 个文件，其余 {files.length - 8} 个文件请前往「数据文件与预览」查看。
                </p>
              )}
            </>
          ) : (
            <p className="muted">当前版本暂无已登记文件。</p>
          )}

          {batches.length > 0 && (
            <div style={{ marginTop: 20 }}>
              <h3 style={{ fontSize: 14, margin: '0 0 8px' }}>入湖批次记录</h3>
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
            </div>
          )}
        </section>

        {/* 3. Column Profile & Sample Data Preview */}
        {hasProfileSection && profile && (
          <section className="card pad" id="intro-preview">
            <div className="introSectionHead">
              <h2><Table2 size={16} /> 字段画像与数据样例</h2>
              <button type="button" className="textLink inline" onClick={() => onSwitchTab('ai')}>
                进入 AI 探索查询 →
              </button>
            </div>

            {profile.data_profile.length > 0 && (
              <>
                <h3 style={{ fontSize: 13.5, margin: '0 0 8px', color: '#334155' }}>
                  字段统计画像（采样 {profile.manifest_summary?.profiled_rows ?? 0} 行）
                </h3>
                <div className="scroll">
                  <table>
                    <thead>
                      <tr>
                        <th>字段名</th>
                        <th>推断类型</th>
                        <th>非空记录</th>
                        <th>空值率</th>
                        <th>唯一值（采样）</th>
                        <th>数值统计 / 示例值</th>
                      </tr>
                    </thead>
                    <tbody>
                      {profile.data_profile.map((col) => (
                        <tr key={col.column}>
                          <td><code>{col.column}</code></td>
                          <td><span className="metaPill">{col.inferred_type || 'string'}</span></td>
                          <td>{col.non_null}</td>
                          <td>{(col.null_rate * 100).toFixed(1)}%</td>
                          <td>{col.distinct_count_sampled}</td>
                          <td className="wrap">
                            {col.min !== undefined && col.max !== undefined ? (
                              <small>范围 {col.min} ~ {col.max}{col.mean !== undefined ? ` · 均值 ${col.mean}` : ''}</small>
                            ) : null}
                            {col.sample_values.join(' · ') || '—'}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </>
            )}

            {profile.sample_rows.length > 0 && sampleCols.length > 0 && (
              <div style={{ marginTop: 18 }}>
                <h3 style={{ fontSize: 13.5, margin: '0 0 8px', color: '#334155' }}>
                  数据样例预览（前 {profile.sample_rows.length} 条）
                </h3>
                <div className="scroll">
                  <table className="preview">
                    <thead>
                      <tr>
                        <th>#</th>
                        {sampleCols.map((c) => <th key={c}>{c}</th>)}
                      </tr>
                    </thead>
                    <tbody>
                      {profile.sample_rows.map((row, ri) => (
                        <tr key={ri}>
                          <td>{ri + 1}</td>
                          {sampleCols.map((c) => (
                            <td key={c}>
                              {typeof row[c] === 'string'
                                ? String(row[c])
                                : row[c] === null || row[c] === undefined
                                  ? '—'
                                  : JSON.stringify(row[c])}
                            </td>
                          ))}
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>
            )}
          </section>
        )}

        {/* 4. Quick Usage & Code Snippets */}
        <section className="card pad" id="intro-usage">
          <div className="introSectionHead">
            <h2><Terminal size={16} /> 快速使用与代码接入</h2>
            <div className="inline">
              <div className="usageTabs">
                {([
                  ['python', 'Python SDK'],
                  ['cli', 'CLI (hdg)'],
                  ['api', 'AI 探索 API'],
                ] as const).map(([k, label]) => (
                  <button
                    key={k}
                    type="button"
                    className={usageTab === k ? 'active' : ''}
                    onClick={() => setUsageTab(k)}
                  >
                    {label}
                  </button>
                ))}
              </div>
              <CopyButton text={snippets[usageTab]} label="复制代码" compact />
            </div>
          </div>
          <pre className="cmdBlock">{snippets[usageTab]}</pre>
        </section>

        {/* 5. Source, License & Citation */}
        <section className="card pad" id="intro-citation">
          <div className="introSectionHead">
            <h2><Quote size={16} /> 数据来源、授权与引用</h2>
            <CopyButton text={bibtex} label="复制 BibTeX" compact />
          </div>
          <div className="citationMeta">
            <div>
              <small>数据来源</small>
              <b>{card.source || '待补充'}</b>
            </div>
            <div>
              <small>授权协议</small>
              <b>{card.license || '待补充'}</b>
            </div>
          </div>
          {lineage?.upstream && lineage.upstream.length > 0 && (
            <p className="muted" style={{ marginTop: 10 }}>
              上游血缘来源：
              {lineage.upstream.map((edge, i) => (
                <span key={edge.id}>
                  {i > 0 ? '、' : ' '}
                  <button
                    type="button"
                    className="textLink inline"
                    onClick={() => onReload(edge.dataset_id, edge.revision_id || undefined)}
                  >
                    {edge.title} ({edge.slug})
                  </button>
                </span>
              ))}
            </p>
          )}
          <pre className="cmdBlock" style={{ marginTop: 12 }}>{bibtex}</pre>
        </section>
      </div>

      {/* Right Sticky Sidebar */}
      <aside className="introSide">
        <section className="card tocCard">
          <h3>文档目录</h3>
          <ul className="tocList">
            {tocItems.map((item) => (
              <li key={item.id}>
                <button
                  type="button"
                  className={`tocLink tocL${Math.min(item.level, 3)}`}
                  onClick={() => {
                    document.getElementById(item.id)?.scrollIntoView({ behavior: 'smooth', block: 'start' })
                  }}
                >
                  {item.text}
                </button>
              </li>
            ))}
          </ul>
        </section>

        <section className="card sideCard">
          <h3>数据集属性</h3>
          <div className="metaList">
            <div className="metaRow">
              <span>唯一标识</span>
              <div className="metaVal">
                <code>{card.slug}</code>
                <CopyButton text={card.slug} label="复制" compact />
              </div>
            </div>
            <div className="metaRow">
              <span>数据集形态</span>
              <div className="metaVal">
                <span className={`kindBadge ${card.dataset_kind || 'RAW'}`} style={{ marginLeft: 0 }}>
                  {datasetKindLabels[card.dataset_kind || 'RAW'] || card.dataset_kind || '原始数据'}
                </span>
                {card.master_domain && <small>{card.master_domain} / {card.entity_key_field}</small>}
              </div>
            </div>
            <div className="metaRow">
              <span>数据分类</span>
              <div className="metaVal">{card.category || '未分类'}</div>
            </div>
            <div className="metaRow">
              <span>主要模态</span>
              <div className="metaVal">{card.modality}</div>
            </div>
            <div className="metaRow">
              <span>研究任务</span>
              <div className="metaVal">{card.task || '待填写'}</div>
            </div>
            <div className="metaRow">
              <span>数据来源</span>
              <div className="metaVal">{card.source || '待填写'}</div>
            </div>
            <div className="metaRow">
              <span>授权协议</span>
              <div className="metaVal">{card.license || '待填写'}</div>
            </div>
            <div className="metaRow">
              <span>数据标签</span>
              <div className="metaVal">
                {tagList.length
                  ? tagList.map((t) => <span key={t} className="tagBadge">{t}</span>)
                  : '—'}
              </div>
            </div>
            <div className="metaRow">
              <span>负责人</span>
              <div className="metaVal">{card.owner_name}</div>
            </div>
            <div className="metaRow">
              <span>更新时间</span>
              <div className="metaVal">{date(card.updated_at)}</div>
            </div>
            <div className="metaRow">
              <span>清单摘要</span>
              <div className="metaVal">
                {card.manifest_digest && card.manifest_digest.trim() && card.manifest_digest.trim() !== '—' ? (
                  <>
                    <code className="mono" title={card.manifest_digest}>
                      {card.manifest_digest.slice(0, 16)}…
                    </code>
                    <CopyButton text={card.manifest_digest} label="复制" compact />
                  </>
                ) : (
                  '—'
                )}
              </div>
            </div>
            <div className="metaRow">
              <span>规范摘要</span>
              <div className="metaVal">
                {card.spec_digest ? (
                  <code className="mono" title={card.spec_digest}>
                    {card.spec_digest.slice(0, 16)}…
                  </code>
                ) : (
                  '历史未绑定'
                )}
              </div>
            </div>
          </div>
        </section>

        <section className="card sideCard">
          <h3>快速取数</h3>
          <pre className="cmdBlock sideCmd">{quickPullCmd}</pre>
          <div className="sideActionStack">
            <CopyButton text={quickPullCmd} label="复制拉取命令" compact />
            <button type="button" className="compactBtn" onClick={() => onSwitchTab('files')}>
              浏览数据文件
            </button>
            <button type="button" className="compactBtn" onClick={() => onSwitchTab('ai')}>
              AI 探索查询
            </button>
            <button type="button" className="compactBtn" onClick={onOpenSdk}>
              完整 SDK 命令
            </button>
          </div>
        </section>

        {(lineage?.upstream?.length || lineage?.downstream?.length) ? (
          <section className="card sideCard">
            <h3>血缘关联</h3>
            {lineage.upstream.length > 0 && (
              <div className="lineageMini">
                <small>上游来源（{lineage.upstream.length}）</small>
                {lineage.upstream.map((edge) => (
                  <button
                    key={edge.id}
                    type="button"
                    className="textLink inline"
                    onClick={() => onReload(edge.dataset_id, edge.revision_id || undefined)}
                  >
                    ↑ {edge.title} ({edge.slug})
                  </button>
                ))}
              </div>
            )}
            {lineage.downstream.length > 0 && (
              <div className="lineageMini" style={{ marginTop: 10 }}>
                <small>下游派生 / 主数据（{lineage.downstream.length}）</small>
                {lineage.downstream.map((edge) => (
                  <button
                    key={edge.id}
                    type="button"
                    className="textLink inline"
                    onClick={() => onReload(edge.dataset_id, edge.revision_id || undefined)}
                  >
                    ↓ {edge.title} ({edge.slug})
                  </button>
                ))}
              </div>
            )}
          </section>
        ) : null}
      </aside>
    </div>
  )
}
