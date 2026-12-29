import { useEffect, useState } from 'react'
import { api, date, PageResponse, size, taskStates } from './api'
import { Pagination, useClientPagination } from './shared'

type TaskRow = {
  id: string
  code: string
  dataset_slug: string
  revision_number: number
  creator_name: string
  client_type: string
  strategy: string
  state: string
  total_files: number
  total_bytes: number
  confirmed_bytes: number
  object_count: number
  objects_done: number
  error_message: string
  last_activity_at: string
}

type TaskDetail = {
  task: TaskRow & { manifest_digest: string }
  objects: {
    id: string
    kind: string
    display_name: string
    total_bytes: number
    confirmed_bytes: number
    part_count: number
    state: string
  }[]
  receipt?: { code: string; file_count: number; row_count: number; new_generation: number; manifest_digest: string } | null
}

export function DataLakeDiagram() {
  const tiers = [
    {
      cls: 'ice',
      title: '传输暂存',
      sub: 'staging',
      mid1: '块、传输包、待核对清单',
      mid2: '以任务 ID 隔离，可重试、可取消',
      right1: '仅任务参与者查看进度',
      right2: '不进入目录、不计资产',
      arrow: '↓ 逐块核对、还原目录、逐件校验、解析和字典检查',
    },
    {
      cls: 'ice',
      title: '原始层',
      sub: 'raw',
      mid1: '不可变原始字节、文件摘要',
      mid2: '受管本地目录，复用未变的对象',
      right1: '实体就绪后才允许登记',
      right2: '物理路径不对用户开放',
      arrow: '↓ 校验权限与草稿代次，在一个数据库事务中登记本批次',
    },
    {
      cls: 'ice',
      title: '治理层',
      sub: 'curated',
      mid1: '批次、行记录、样本关联、质量报告',
      mid2: 'PostgreSQL 持有草稿清单及来源',
      right1: '提交成功即入湖',
      right2: '编辑与审核员可查',
      arrow: '↓ 审核固定清单与规范快照，原子更新发布指针',
    },
    {
      cls: 'mint',
      title: '发布层',
      sub: 'published',
      mid1: '只读版本、字典快照、可下载清单',
      mid2: '版本共享原件，按授权范围取用',
      right1: '读者可按指定版本获取',
      right2: '可撤回并保留历史证据',
      arrow: '',
    },
  ]

  return (
    <div className="lakeDiagram">
      {tiers.map((t) => (
        <div key={t.sub}>
          <div className={'lakeTier ' + t.cls}>
            <div className="lakeLeft">
              <strong>{t.title}</strong>
              <code>{t.sub}</code>
            </div>
            <div className="lakeMid">
              <div>{t.mid1}</div>
              <small>{t.mid2}</small>
            </div>
            <div className="lakeRight">
              <div>{t.right1}</div>
              <small>{t.right2}</small>
            </div>
          </div>
          {t.arrow && <div className="lakeArrow">{t.arrow}</div>}
        </div>
      ))}
    </div>
  )
}

export function TransfersPage({ workspaceId }: { workspaceId: number }) {
  const [tasks, setTasks] = useState<TaskRow[]>([])
  const [total, setTotal] = useState(0)
  const [page, setPage] = useState(1)
  const [pageSize, setPageSize] = useState(10)
  const [selectedId, setSelectedId] = useState<string>()
  const [detail, setDetail] = useState<TaskDetail>()
  const [errors, setErrors] = useState<{ stage: string; path: string; line_num?: number; code: string; message: string }[]>([])
  const [tab, setTab] = useState<'progress' | 'errors' | 'receipt'>('progress')
  const [errMsg, setErrMsg] = useState('')
  const objPager = useClientPagination(detail?.objects || [], 10)
  const errPager = useClientPagination(errors, 10)

  async function loadList(overridePage?: number, overrideSize?: number) {
    try {
      const p = overridePage ?? page
      const s = overrideSize ?? pageSize
      const res = await api<PageResponse<TaskRow>>(`/workspaces/${workspaceId}/transfers?page=${p}&page_size=${s}`)
      setTasks(res.items)
      setTotal(res.total)
      if (res.page !== p) setPage(res.page)
    } catch (e) {
      setErrMsg((e as Error).message)
    }
  }

  async function loadDetail(tid: string) {
    try {
      const [d, errs] = await Promise.all([
        api<TaskDetail>(`/workspaces/${workspaceId}/transfers/${tid}`),
        api<typeof errors>(`/workspaces/${workspaceId}/transfers/${tid}/errors`),
      ])
      setDetail(d)
      setErrors(errs)
      setSelectedId(tid)
    } catch (e) {
      setErrMsg((e as Error).message)
    }
  }

  useEffect(() => {
    setPage(1)
  }, [workspaceId])

  useEffect(() => {
    loadList()
  }, [workspaceId, page, pageSize])

  if (selectedId && detail) {
    const t = detail.task
    const pct = t.total_bytes > 0 ? Math.min(100, Math.round((t.confirmed_bytes / t.total_bytes) * 100)) : 0
    return (
      <div className="pageStack">
        <div className="pageHead">
          <div>
            <button className="textLink" onClick={() => { setSelectedId(undefined); loadList() }}>
              ← 返回传输中心
            </button>
            <h1 style={{ marginTop: 6 }}>{t.dataset_slug} · v{t.revision_number}</h1>
            <p>
              任务 {t.code} · {t.client_type} · 最近活动 {date(t.last_activity_at)}
            </p>
          </div>
          <div className="btnRow">
            {t.state === 'TRANSFERRING' && (
              <button onClick={() => api(`/workspaces/${workspaceId}/transfers/${t.id}/pause`, 'POST').then(() => loadDetail(t.id))}>
                暂停任务
              </button>
            )}
            {t.state === 'PAUSED' && (
              <button className="primary" onClick={() => api(`/workspaces/${workspaceId}/transfers/${t.id}/resume`, 'POST').then(() => loadDetail(t.id))}>
                继续任务
              </button>
            )}
            {!['INGESTED', 'CANCELLED', 'INGESTING'].includes(t.state) && (
              <button onClick={() => api(`/workspaces/${workspaceId}/transfers/${t.id}/cancel`, 'POST').then(() => loadDetail(t.id))}>
                取消任务
              </button>
            )}
          </div>
        </div>

        <nav className="tabs">
          <button className={tab === 'progress' ? 'active' : ''} onClick={() => setTab('progress')}>
            传输进度
          </button>
          <button className={tab === 'errors' ? 'active' : ''} onClick={() => setTab('errors')}>
            失败明细 <span>{errors.length}</span>
          </button>
          <button className={tab === 'receipt' ? 'active' : ''} onClick={() => setTab('receipt')}>
            入湖记录
          </button>
        </nav>

        {tab === 'progress' && (
          <>
            <section className="card pad">
              <div className="cardHead" style={{ padding: 0, border: 0, marginBottom: 12 }}>
                <strong>总传输进度</strong>
                <span className={'pill ' + (t.state === 'INGESTED' ? 'mint' : t.state === 'PAUSED' ? 'amber' : t.state === 'FAILED' || t.state === 'CONFLICT' ? 'rose' : 'neutral')}>
                  {taskStates[t.state] || t.state}
                </span>
              </div>
              <div className="progressTrack">
                <div className="progressFill" style={{ width: `${pct}%` }} />
              </div>
              <div className="progressMeta">
                <span>
                  服务端已确认 {size(t.confirmed_bytes)} / {size(t.total_bytes)}
                </span>
                <b>{pct}%</b>
              </div>
            </section>
            <section className="card">
              <div className="scroll">
                <table>
                  <thead>
                    <tr>
                      <th>传输对象</th>
                      <th>方式</th>
                      <th>服务端已确认</th>
                      <th>状态</th>
                    </tr>
                  </thead>
                  <tbody>
                    {objPager.pageItems.map((o) => (
                      <tr key={o.id}>
                        <td>{o.display_name}</td>
                        <td>{o.kind === 'PACK' ? '小文件打包' : o.part_count > 1 ? '分块' : '单文件'}</td>
                        <td>
                          {size(o.confirmed_bytes)} / {size(o.total_bytes)}（{o.part_count} 块）
                        </td>
                        <td>
                          <span className={'pill ' + (o.state === 'VERIFIED' || o.state === 'COMPLETE' ? 'mint' : 'amber')}>
                            {o.state === 'VERIFIED' ? '已校验' : o.state === 'COMPLETE' ? '已传完' : '传输中'}
                          </span>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              <Pagination page={objPager.page} pageSize={objPager.pageSize} total={objPager.total} unit="个对象" onChange={objPager.onPageChange} />
            </section>
          </>
        )}

        {tab === 'errors' && (
          <section className="card">
            <div className="scroll">
              <table>
                <thead>
                  <tr>
                    <th>阶段</th>
                    <th>路径</th>
                    <th>行号</th>
                    <th>错误码</th>
                    <th>说明</th>
                  </tr>
                </thead>
                <tbody>
                  {errPager.pageItems.map((e, i) => (
                    <tr key={i}>
                      <td>{e.stage}</td>
                      <td>{e.path || '—'}</td>
                      <td>{e.line_num ?? '—'}</td>
                      <td>
                        <code>{e.code}</code>
                      </td>
                      <td className="wrap">{e.message}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            {errors.length ? (
              <Pagination page={errPager.page} pageSize={errPager.pageSize} total={errPager.total} unit="条错误" onChange={errPager.onPageChange} />
            ) : (
              <div className="blank">暂无失败明细</div>
            )}
          </section>
        )}

        {tab === 'receipt' && (
          <section className="card pad">
            {detail.receipt ? (
              <dl>
                <div><dt>批次号</dt><dd><code>{detail.receipt.code}</code></dd></div>
                <div><dt>登记文件数</dt><dd>{detail.receipt.file_count}</dd></div>
                <div><dt>结构化行数</dt><dd>{detail.receipt.row_count}</dd></div>
                <div><dt>草稿新代次</dt><dd>gen {detail.receipt.new_generation}</dd></div>
                <div><dt>清单摘要</dt><dd className="mono">{detail.receipt.manifest_digest}</dd></div>
              </dl>
            ) : (
              <p>任务 {t.code} 尚未入湖。全部对象通过校验后将原子写入草稿。</p>
            )}
          </section>
        )}

        <div className="calloutRow">
          <b>任务 {t.code}</b>
          <span>
            {t.state === 'INGESTED'
              ? '已完成入湖登记，请前往数据集详情审核发布。'
              : '仅服务端持久确认的字节计入进度，恢复后仅需补传缺失分块。'}
          </span>
        </div>
      </div>
    )
  }

  return (
    <div className="pageStack">
      <div className="pageHead">
        <div>
          <h1>我的传输</h1>
          <p>查看网页与客户端 SDK 发起的批次上传任务、断点进度与入湖回执。</p>
        </div>
      </div>
      {errMsg && <p className="error">{errMsg}</p>}
      <section className="card">
        <div className="scroll">
          <table>
            <thead>
              <tr>
                <th>任务号</th>
                <th>数据集 / 版本</th>
                <th>来源端</th>
                <th>文件数</th>
                <th>进度</th>
                <th>状态</th>
                <th>最近活动</th>
              </tr>
            </thead>
            <tbody>
              {tasks.map((t) => {
                const pct = t.total_bytes > 0 ? Math.min(100, Math.round((t.confirmed_bytes / t.total_bytes) * 100)) : 0
                return (
                  <tr key={t.id} className="clickable" onClick={() => loadDetail(t.id)}>
                    <td>
                      <code>{t.code}</code>
                    </td>
                    <td>
                      {t.dataset_slug} · v{t.revision_number}
                    </td>
                    <td>
                      <span className="pill neutral">{t.client_type}</span>
                    </td>
                    <td>{t.total_files}</td>
                    <td>{pct}%</td>
                    <td>
                      <span className={'pill ' + (t.state === 'INGESTED' ? 'mint' : t.state === 'PAUSED' ? 'amber' : t.state === 'FAILED' || t.state === 'CONFLICT' ? 'rose' : 'neutral')}>
                        {taskStates[t.state] || t.state}
                      </span>
                    </td>
                    <td>{date(t.last_activity_at)}</td>
                  </tr>
                )
              })}
            </tbody>
          </table>
        </div>
        {tasks.length ? (
          <Pagination
            page={page}
            pageSize={pageSize}
            total={total}
            unit="条任务"
            onChange={(nextPage, nextSize) => {
              setPage(nextSize !== pageSize ? 1 : nextPage)
              setPageSize(nextSize)
            }}
          />
        ) : (
          <div className="blank">暂无传输任务。使用客户端 SDK 执行 hdg push 后将在此显示实时进度。</div>
        )}
      </section>
      <section className="card pad">
        <h2 style={{ marginBottom: 14 }}>数据湖入湖架构</h2>
        <DataLakeDiagram />
      </section>
    </div>
  )
}
