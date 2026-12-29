import { ReactNode, useEffect, useMemo, useRef, useState } from 'react'
import { Activity, Archive, AudioLines, Boxes, ChevronLeft, ChevronRight, File, FileText, Image, Search, Sheet, Video, X } from 'lucide-react'
import { actions, api, AuditEvent, date, PageResponse, states } from './api'

export const modalityIcons: Record<string, typeof File> = {
  表格: Sheet,
  文本: FileText,
  图像: Image,
  音频: AudioLines,
  视频: Video,
  多模态: Boxes,
  其他: File,
}

export function Mark({ kind }: { kind: string }) {
  const Icon = modalityIcons[kind] || File
  const idx = Math.max(0, Object.keys(modalityIcons).indexOf(kind))
  return (
    <span className={'mark m' + idx}>
      <Icon size={20} />
    </span>
  )
}

export function StateBadge({ state, archived = false }: { state: string; archived?: boolean }) {
  if (archived) {
    return (
      <span className="pill amber">
        <Archive size={12} /> 已归档
      </span>
    )
  }
  const cls =
    state === 'PUBLISHED' || state === 'INGESTED' || state === 'VERIFIED' || state === 'ACTIVE'
      ? 'mint'
      : state === 'DRAFT' || state === 'REVIEW' || state === 'PAUSED' || state === 'PENDING'
        ? 'amber'
        : state === 'LOCKED' || state === 'WITHDRAWN' || state === 'FAILED' || state === 'CONFLICT'
          ? 'rose'
          : 'neutral'
  return <span className={'pill ' + cls}>{states[state] || state}</span>
}

export function Modal({
  children,
  title,
  close,
  wide = false,
}: {
  children: ReactNode
  title: string
  close: () => void
  wide?: boolean
}) {
  const dialog = useRef<HTMLDialogElement>(null)
  useEffect(() => {
    dialog.current?.showModal()
  }, [])
  return (
    <dialog
      ref={dialog}
      onCancel={(e) => {
        if (e.target === dialog.current) close()
      }}
      className={wide ? 'wide' : ''}
      aria-label={title}
    >
      <div className="modalHead">
        <h2>{title}</h2>
        <button aria-label="关闭" className="icon" onClick={close}>
          <X />
        </button>
      </div>
      {children}
    </dialog>
  )
}

function buildPageNumbers(current: number, totalPages: number): (number | 'ellipsis')[] {
  if (totalPages <= 7) {
    return Array.from({ length: totalPages }, (_, i) => i + 1)
  }
  const pages: (number | 'ellipsis')[] = [1]
  const start = Math.max(2, current - 1)
  const end = Math.min(totalPages - 1, current + 1)
  if (start > 2) pages.push('ellipsis')
  for (let p = start; p <= end; p++) pages.push(p)
  if (end < totalPages - 1) pages.push('ellipsis')
  pages.push(totalPages)
  return pages
}

export function Pagination({
  page,
  pageSize,
  total,
  onChange,
  pageSizeOptions = [10, 20, 50],
  unit = '条',
  compact = false,
}: {
  page: number
  pageSize: number
  total: number
  onChange: (page: number, pageSize: number) => void
  pageSizeOptions?: number[]
  unit?: string
  compact?: boolean
}) {
  if (total <= 0) return null
  const totalPages = Math.max(1, Math.ceil(total / Math.max(1, pageSize)))
  const safePage = Math.min(Math.max(1, page), totalPages)
  const start = (safePage - 1) * pageSize + 1
  const end = Math.min(safePage * pageSize, total)
  const nums = buildPageNumbers(safePage, totalPages)
  const sizeChoices = pageSizeOptions.includes(pageSize)
    ? pageSizeOptions
    : [...pageSizeOptions, pageSize].sort((a, b) => a - b)

  return (
    <div className={`paginationBar${compact ? ' compact' : ''}`} role="navigation" aria-label="分页导航">
      <div className="paginationInfo">
        共 <b>{total.toLocaleString()}</b> {unit} · 第 {start}–{end} 项
      </div>
      <div className="paginationControls">
        <select
          aria-label="每页条数"
          className="pageSizeSelect"
          value={pageSize}
          onChange={(e) => onChange(1, Number(e.target.value))}
        >
          {sizeChoices.map((n) => (
            <option key={n} value={n}>
              每页 {n} 条
            </option>
          ))}
        </select>
        <button
          type="button"
          className="pageBtn"
          aria-label="上一页"
          disabled={safePage <= 1}
          onClick={() => onChange(safePage - 1, pageSize)}
        >
          <ChevronLeft size={14} />
        </button>
        {nums.map((item, idx) =>
          item === 'ellipsis' ? (
            <span key={`e-${idx}`} className="pageEllipsis">…</span>
          ) : (
            <button
              key={item}
              type="button"
              className={`pageBtn${item === safePage ? ' active' : ''}`}
              aria-current={item === safePage ? 'page' : undefined}
              onClick={() => onChange(item, pageSize)}
            >
              {item}
            </button>
          ),
        )}
        <button
          type="button"
          className="pageBtn"
          aria-label="下一页"
          disabled={safePage >= totalPages}
          onClick={() => onChange(safePage + 1, pageSize)}
        >
          <ChevronRight size={14} />
        </button>
      </div>
    </div>
  )
}

export function useClientPagination<T>(items: T[], defaultPageSize = 10) {
  const [page, setPage] = useState(1)
  const [pageSize, setPageSize] = useState(defaultPageSize)
  const total = items.length
  const totalPages = Math.max(1, Math.ceil(total / Math.max(1, pageSize)))
  const safePage = Math.min(page, totalPages)

  useEffect(() => {
    if (page > totalPages) setPage(totalPages)
  }, [page, totalPages])

  const pageItems = useMemo(() => {
    const start = (safePage - 1) * pageSize
    return items.slice(start, start + pageSize)
  }, [items, safePage, pageSize])

  return {
    page: safePage,
    pageSize,
    total,
    totalPages,
    pageItems,
    setPage,
    onPageChange: (nextPage: number, nextSize: number) => {
      if (nextSize !== pageSize) {
        setPageSize(nextSize)
        setPage(1)
      } else {
        setPage(nextPage)
      }
    },
  }
}

export function HistoryTable({
  workspaceId,
  datasetId,
  refresh = 0,
}: {
  workspaceId: number
  datasetId?: number
  refresh?: number
}) {
  const [events, setEvents] = useState<AuditEvent[]>()
  const [total, setTotal] = useState(0)
  const [page, setPage] = useState(1)
  const [pageSize, setPageSize] = useState(15)
  const [search, setSearch] = useState('')
  const [debouncedSearch, setDebouncedSearch] = useState('')
  const [outcome, setOutcome] = useState('')
  const [error, setError] = useState('')

  useEffect(() => {
    const t = setTimeout(() => {
      setDebouncedSearch(search.trim())
      setPage(1)
    }, 200)
    return () => clearTimeout(t)
  }, [search])

  useEffect(() => {
    setPage(1)
  }, [workspaceId, datasetId, outcome])

  useEffect(() => {
    let active = true
    setError('')
    const params = new URLSearchParams({
      page: String(page),
      page_size: String(pageSize),
    })
    if (datasetId) params.set('dataset', String(datasetId))
    if (debouncedSearch) params.set('q', debouncedSearch)
    if (outcome) params.set('outcome', outcome)
    api<PageResponse<AuditEvent>>(`/workspaces/${workspaceId}/events?${params}`)
      .then((res) => {
        if (!active) return
        setEvents(res.items)
        setTotal(res.total)
        if (res.page !== page) setPage(res.page)
      })
      .catch((e) => active && setError(e.message))
    return () => {
      active = false
    }
  }, [workspaceId, datasetId, refresh, page, pageSize, debouncedSearch, outcome])

  if (error) return <p className="error">{error}</p>
  return (
    <section className="card">
      <div className="cardHead">
        <div className="inline" style={{ gap: 10 }}>
          <strong>
            <Activity size={17} /> 审计记录
          </strong>
          <span className="muted">按权限分页展示（共 {total.toLocaleString()} 条）</span>
        </div>
        <div className="auditFilters">
          <div className="searchBox compact">
            <Search size={14} />
            <input
              aria-label="搜索审计记录"
              type="search"
              placeholder="搜索操作人、动作、对象或详情"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
            />
          </div>
          <select aria-label="结果筛选" value={outcome} onChange={(e) => setOutcome(e.target.value)}>
            <option value="">全部结果</option>
            <option value="SUCCESS">成功</option>
            <option value="FAILED">失败</option>
            <option value="DENIED">拒绝</option>
          </select>
        </div>
      </div>
      <div className="scroll">
        <table>
          <thead>
            <tr>
              <th>时间</th>
              <th>操作人</th>
              <th>来源端</th>
              <th>对象</th>
              <th>动作</th>
              <th>结果</th>
              <th>详情</th>
            </tr>
          </thead>
          <tbody>
            {events?.map((e) => (
              <tr key={e.id}>
                <td className="nowrap">{date(e.happened_at)}</td>
                <td>{e.actor}</td>
                <td>
                  <span className="pill neutral">{e.client_type || 'WEB'}</span>
                </td>
                <td>
                  {e.slug ? `${e.slug}${e.number ? ` · v${e.number}` : ''}` : e.resource_type || '—'}
                </td>
                <td>{actions[e.action] || e.action}</td>
                <td>
                  <span className={'pill ' + (e.outcome === 'DENIED' || e.outcome === 'FAILED' ? 'rose' : 'mint')}>
                    {e.outcome === 'DENIED' ? '拒绝' : e.outcome === 'FAILED' ? '失败' : '成功'}
                  </span>
                </td>
                <td className="wrap">{e.detail || '—'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {events?.length ? (
        <Pagination
          page={page}
          pageSize={pageSize}
          total={total}
          unit="条记录"
          pageSizeOptions={[15, 30, 50]}
          onChange={(nextPage, nextSize) => {
            setPage(nextSize !== pageSize ? 1 : nextPage)
            setPageSize(nextSize)
          }}
        />
      ) : (
        <div className="blank">{events ? '暂无符合筛选条件的审计记录' : '读取中…'}</div>
      )}
    </section>
  )
}
