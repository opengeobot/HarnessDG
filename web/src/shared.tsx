import { useEffect, useRef, useState, ReactNode } from 'react'
import { Archive, AudioLines, Boxes, File, FileText, Image, Sheet, Video, X, Activity } from 'lucide-react'
import { actions, api, Card, date, Event, states } from './api'

export const icons = {
  表格: Sheet,
  文本: FileText,
  图像: Image,
  音频: AudioLines,
  视频: Video,
  多模态: Boxes,
  其他: File,
}
export function Mark({ kind }: { kind: string }) {
  const Icon = icons[kind as keyof typeof icons] || File
  return (
    <span className={'mark m' + Object.keys(icons).indexOf(kind)}>
      <Icon size={20} />
    </span>
  )
}
export function State({ card }: { card: Card }) {
  return (
    <span className={'state ' + (card.archived ? 'archived' : card.state)}>
      {card.archived ? (
        <>
          <Archive size={12} /> 已归档
        </>
      ) : (
        states[card.state]
      )}
    </span>
  )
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

export function History({ dataset, refresh = 0 }: { dataset?: number; refresh?: number }) {
  const [events, setEvents] = useState<Event[]>()
  const [error, setError] = useState('')
  useEffect(() => {
    let active = true
    setError('')
    api<Event[]>('/events' + (dataset ? '?dataset=' + dataset : ''))
      .then((items) => active && setEvents(items))
      .catch((e) => active && setError(e.message))
    return () => {
      active = false
    }
  }, [dataset, refresh])
  if (error) return <p className="error">{error}</p>
  return (
    <section className="surface">
      <div className="subhead">
        <strong>
          <Activity /> 操作记录
        </strong>
        <span>最近 200 条</span>
      </div>
      <div className="scroll">
        <table>
          <thead>
            <tr>
              <th>时间</th>
              <th>操作人</th>
              <th>数据集</th>
              <th>操作</th>
              <th>详情</th>
            </tr>
          </thead>
          <tbody>
            {events?.map((e) => (
              <tr key={e.id}>
                <td>{date(e.happened_at)}</td>
                <td>{e.actor}</td>
                <td>
                  {e.slug} {e.number ? '· v' + e.number : ''}
                </td>
                <td>{actions[e.action] || e.action}</td>
                <td className="wrap">{e.detail || '—'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      {!events?.length && <div className="blank">{events ? '暂无操作记录' : '读取中…'}</div>}
    </section>
  )
}
