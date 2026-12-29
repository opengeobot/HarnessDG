import { ReactNode, useEffect, useRef, useState } from 'react'
import { Activity, Archive, AudioLines, Boxes, File, FileText, Image, Sheet, Video, X } from 'lucide-react'
import { actions, api, AuditEvent, date, states } from './api'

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
  const [error, setError] = useState('')
  useEffect(() => {
    let active = true
    setError('')
    const q = datasetId ? `?dataset=${datasetId}&limit=200` : '?limit=200'
    api<AuditEvent[]>(`/workspaces/${workspaceId}/events${q}`)
      .then((items) => active && setEvents(items))
      .catch((e) => active && setError(e.message))
    return () => {
      active = false
    }
  }, [workspaceId, datasetId, refresh])

  if (error) return <p className="error">{error}</p>
  return (
    <section className="card">
      <div className="cardHead">
        <strong>
          <Activity size={17} /> 审计记录
        </strong>
        <span className="muted">按权限展示最近 200 条</span>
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
      {!events?.length && <div className="blank">{events ? '暂无符合权限范围的审计记录' : '读取中…'}</div>}
    </section>
  )
}
