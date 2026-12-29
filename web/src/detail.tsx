import { FormEvent, useEffect, useState } from 'react'
import {
  Archive,
  ArchiveRestore,
  Check,
  ChevronLeft,
  ChevronRight,
  CircleAlert,
  Download,
  FilePlus2,
  FileText,
  GitFork,
  Pencil,
  ShieldCheck,
  Trash2,
  Undo2,
  UploadCloud,
} from 'lucide-react'
import { Actor, api, Asset, Detail, filePath, size, states, date } from './api'
import { History, Mark, Modal, State } from './shared'
import { CardForm, Upload } from './forms'

type Rows = { total: number; rows: Record<string, unknown>[] }
function Preview({
  file,
  rev,
  close,
  onDownload,
}: {
  file: Asset
  rev: number
  close: () => void
  onDownload: (file: Asset) => void
}) {
  const [page, setPage] = useState(1)
  const [result, setResult] = useState<Rows>()
  const [media, setMedia] = useState('')
  const [error, setError] = useState('')
  useEffect(() => {
    let active = true,
      url = ''
    setError('')
    async function load() {
      const path = filePath(rev, file)
      if (file.row_count) {
        setResult(undefined)
        const table = await api<Rows>(path + '/rows?page=' + page)
        if (active) setResult(table)
      } else if (file.kind !== 'binary') {
        const blob = await api<Blob>(path + '/content')
        if (!active) return
        if (file.kind === 'text') {
          const bytes = new Uint8Array(await blob.slice(0, 65536).arrayBuffer())
          let end = bytes.length
          if (blob.size > 65536 && end > 0) {
            let i = end - 1
            while (i >= 0 && (bytes[i] & 0xc0) === 0x80) i--
            if (i >= 0) {
              const b = bytes[i]
              const need = (b & 0xe0) === 0xc0 ? 2 : (b & 0xf0) === 0xe0 ? 3 : (b & 0xf8) === 0xf0 ? 4 : 1
              if (end - i < need) end = i
            }
          }
          const text = new TextDecoder('utf-8').decode(bytes.subarray(0, end))
          if (active) setMedia(text)
        } else {
          const extension = file.filename.split('.').pop()!.toLowerCase()
          const type =
            file.kind + '/' + (extension === 'jpg' ? 'jpeg' : extension === 'mp3' ? 'mpeg' : extension)
          url = URL.createObjectURL(blob.slice(0, blob.size, type))
          setMedia(url)
        }
      }
    }
    load().catch((e) => active && setError(e.message))
    return () => {
      active = false
      if (url) URL.revokeObjectURL(url)
    }
  }, [file, rev, page])
  const fields = Object.keys(result?.rows[0] || {})
  const fail = () => setError('浏览器无法预览该格式，请下载原件查看。')
  return (
    <Modal title={file.filename} close={close} wide>
      <div className="facts">
        {file.subset} / {file.split}　·　{size(file.bytes)}　·　
        {file.row_count ? file.row_count + ' 行' : file.kind}
      </div>
      {error ? (
        <div className="previewFallback">
          <p className="error">{error}</p>
          <button className="primary" onClick={() => onDownload(file)}>
            <Download /> 下载原件
          </button>
        </div>
      ) : file.row_count > 0 ? (
        result ? (
          <>
            <div className="scroll">
              <table className="preview">
                <thead>
                  <tr>
                    <th>#</th>
                    {fields.map((k) => (
                      <th key={k}>{k}</th>
                    ))}
                  </tr>
                </thead>
                <tbody>
                  {result.rows.map((row, i) => (
                    <tr key={i}>
                      <td>{(page - 1) * 20 + i + 1}</td>
                      {fields.map((k) => (
                        <td key={k}>
                          {typeof row[k] === 'string' ? String(row[k]) : JSON.stringify(row[k])}
                        </td>
                      ))}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <footer>
              <small>
                第 {page} / {Math.ceil(result.total / 20)} 页 · 共 {result.total.toLocaleString()} 条
              </small>
              <button aria-label="上一页" disabled={page === 1} onClick={() => setPage(page - 1)}>
                <ChevronLeft />
              </button>
              <button
                aria-label="下一页"
                disabled={page * 20 >= result.total}
                onClick={() => setPage(page + 1)}
              >
                <ChevronRight />
              </button>
            </footer>
          </>
        ) : (
          <p>读取中…</p>
        )
      ) : file.kind === 'binary' ? (
        <div className="previewFallback">
          <p>该格式仅支持下载原件。</p>
          <button className="primary" onClick={() => onDownload(file)}>
            <Download /> 下载原件
          </button>
        </div>
      ) : !media ? (
        <p>读取中…</p>
      ) : file.kind === 'text' ? (
        <>
          <small>{file.bytes > 65536 ? '仅显示前 64 KiB，完整内容请下载原件' : '纯文本预览（完整内容）'}</small>
          <pre>{media}</pre>
        </>
      ) : file.kind === 'image' ? (
        <img src={media} alt={file.filename} onError={fail} />
      ) : file.kind === 'video' ? (
        <video src={media} controls onError={fail} />
      ) : (
        <audio src={media} controls onError={fail} />
      )}
      <div className="previewFoot">
        <div className="digest">SHA-256　{file.sha256}</div>
        {!error && file.kind !== 'binary' && (
          <button className="compactBtn" onClick={() => onDownload(file)}>
            <Download /> 下载原件
          </button>
        )}
      </div>
    </Modal>
  )
}

type DetailProps = {
  data: Detail
  actor: Actor
  load: (dataset: number, version?: number) => void
  refresh?: number
}
export function Dataset({ data, actor, load, refresh = 0 }: DetailProps) {
  const { card: c, files, versions, blockers } = data
  const [modal, setModal] = useState('')
  const [preview, setPreview] = useState<Asset>()
  const [tab, setTab] = useState('文件与预览')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [group, setGroup] = useState('')
  const [rejectNote, setRejectNote] = useState('')
  const [rejectError, setRejectError] = useState('')
  const editor = actor.role === 'editor',
    reviewer = actor.role === 'reviewer'
  const draft = editor && c.state === 'DRAFT' && !c.archived
  const rev = '/versions/' + c.id
  const warn = c.missing_rows + c.duplicate_rows
  const hashCounts = new Map<string, number>()
  files.forEach((f) => hashCounts.set(f.sha256, (hashCounts.get(f.sha256) || 0) + 1))
  const dupHashes = new Set([...hashCounts.entries()].filter(([, n]) => n > 1).map(([h]) => h))
  function finish(keepVersion?: number) {
    setModal('')
    load(c.dataset_id, keepVersion)
  }
  async function run(path: string, method = 'POST', body?: unknown, keepVersion?: number) {
    setError('')
    setBusy(true)
    try {
      await api(path, method, body)
      finish(keepVersion)
    } catch (e) {
      setError((e as Error).message)
    } finally {
      setBusy(false)
    }
  }
  async function submitReject(e: FormEvent) {
    e.preventDefault()
    const note = rejectNote.trim()
    if (!note) {
      setRejectError('请输入退回原因')
      return
    }
    setRejectError('')
    setBusy(true)
    try {
      await api(rev + '/reject', 'POST', { note })
      setRejectNote('')
      finish()
    } catch (err) {
      setRejectError((err as Error).message)
    } finally {
      setBusy(false)
    }
  }
  async function download(file: Asset) {
    setError('')
    try {
      const blob = await api<Blob>(filePath(c.id, file) + '/content')
      const anchor = document.createElement('a')
      anchor.href = URL.createObjectURL(blob)
      anchor.download = file.filename
      anchor.click()
      setTimeout(() => URL.revokeObjectURL(anchor.href), 10000)
    } catch (e) {
      setError((e as Error).message)
    }
  }
  const quality = (
    <div className="quality">
      <strong>
        <ShieldCheck /> 发布检查
      </strong>
      {blockers.length ? (
        blockers.map((s) => (
          <div key={s} className="issue">
            <CircleAlert />
            {s}
          </div>
        ))
      ) : (
        <div className="good">
          <Check />
          卡片、文件数量与文件去重检查通过
        </div>
      )}
      <p>
        包含空值的记录 <b>{c.missing_rows}</b> 行　文件内重复记录 <b>{c.duplicate_rows}</b> 行
      </p>
      <small>
        按文件分别统计，两项可能重叠。仅检查结构化记录的顶层空值和整行重复。提审及发布时还会核验原件摘要。
      </small>
    </div>
  )
  return (
    <>
      <div className="heading">
        <div>
          <div className="inline">
            <Mark kind={c.modality} />
            <h1>{c.title}</h1>
            <State card={c} />
          </div>
          <p>
            {c.slug}　·　{c.owner_name}　·　<span className="nowrap">{date(c.updated_at)} 更新</span>
          </p>
        </div>
        <fieldset disabled={busy}>
          <select
            aria-label="选择版本"
            value={c.number}
            onChange={(e) => load(c.dataset_id, Number(e.target.value))}
          >
            {versions.map((v) => (
              <option key={v.id} value={v.number}>
                v{v.number} · {states[v.state]}
              </option>
            ))}
          </select>
          {draft && (
            <>
              <button onClick={() => setModal('edit')}>
                <Pencil /> 编辑卡片
              </button>
              <button
                className="primary"
                onClick={() => (blockers.length ? setTab('质量检查') : run(rev + '/submit'))}
              >
                提交审核
              </button>
            </>
          )}
          {editor && !c.archived && c.state === 'PUBLISHED' && versions[0].id === c.id && (
            <button className="primary" onClick={() => run(rev + '/fork')}>
              <GitFork /> 新建版本
            </button>
          )}
          {reviewer && !c.archived && c.state === 'REVIEW' && (
            <>
              <button
                onClick={() => {
                  setRejectNote('')
                  setRejectError('')
                  setModal('reject')
                }}
              >
                <Undo2 />
                退回
              </button>
              <button
                className="primary"
                onClick={() =>
                  confirm('确认核对来源、用途与质量并发布 v' + c.number + '？') && run(rev + '/publish')
                }
              >
                <Check />
                通过并发布
              </button>
            </>
          )}
          {reviewer && (
            <button
              onClick={() =>
                confirm(
                  c.archived
                    ? '确认恢复该数据集的原有可见性？'
                    : '归档后，读者将无法访问所有版本。确认归档？',
                ) &&
                run('/datasets/' + c.dataset_id + (c.archived ? '/restore' : '/archive'), 'POST', undefined, c.number)
              }
            >
              {c.archived ? (
                <>
                  <ArchiveRestore />
                  恢复
                </>
              ) : (
                <>
                  <Archive />
                  归档
                </>
              )}
            </button>
          )}
        </fieldset>
      </div>
      {error && <p className="error">{error}</p>}
      {c.note && <p className="notice">审核备注　{c.note}</p>}
      <div className="stats">
        {[
          [c.files, '文件'],
          [c.rows.toLocaleString(), '结构化行'],
          [size(c.bytes), '原件大小'],
          [blockers.length, '发布阻断项'],
        ].map(([v, l]) => (
          <div key={l}>
            <small>{l}</small>
            <b>{v}</b>
          </div>
        ))}
      </div>
      {warn > 0 && (
        <div className="warning">
          <CircleAlert />{' '}
          <span>
            质量提示　{c.missing_rows} 行含空值，{c.duplicate_rows} 行重复。请核对数据用途。
          </span>
          <button className="link" onClick={() => setTab('质量检查')}>
            查看详情
          </button>
        </div>
      )}
      <nav className="tabs">
        {['文件与预览', '数据集卡片', '质量检查', ...(actor.role === 'reader' ? [] : ['操作记录'])].map(
          (t) => (
            <button className={t === tab ? 'active' : ''} key={t} onClick={() => setTab(t)}>
              {t}
              {t === '质量检查' && (blockers.length > 0 || warn > 0) && <i />}
            </button>
          ),
        )}
      </nav>
      {tab === '文件与预览' && (
        <section className="surface">
          <div className="subhead">
            <select aria-label="筛选子集和分片" value={group} onChange={(e) => setGroup(e.target.value)}>
              <option value="">全部子集与分片</option>
              {[...new Set(files.map((f) => f.subset + ' / ' + f.split))].map((s) => (
                <option key={s}>{s}</option>
              ))}
            </select>
            {draft && (
              <button onClick={() => setModal('upload')} className="primary">
                <UploadCloud />
                上传文件
              </button>
            )}
          </div>
          {files.length ? (
            <div className="scroll">
              <table className="filetable">
                <thead>
                  <tr>
                    <th>文件名</th>
                    <th>子集 / 分片</th>
                    <th>大小</th>
                    <th>结构化行数</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {files
                    .filter((f) => !group || group === f.subset + ' / ' + f.split)
                    .map((f) => (
                      <tr key={f.id}>
                        <td>
                          <button disabled={c.archived} className="link" onClick={() => setPreview(f)}>
                            <FileText />
                            {f.filename}
                          </button>
                          <small>
                            {f.subset} / {f.split} · {size(f.bytes)}
                            {f.row_count ? ' · ' + f.row_count + ' 行' : ''}
                          </small>
                        </td>
                        <td>
                          {f.subset} / {f.split}
                        </td>
                        <td>{size(f.bytes)}</td>
                        <td>{f.row_count || '—'}</td>
                        <td>
                          <button
                            className="icon"
                            title="下载原件"
                            aria-label="下载原件"
                            disabled={c.archived}
                            onClick={() => download(f)}
                          >
                            <Download />
                          </button>
                          {draft && (
                            <button
                              className="icon"
                              disabled={busy}
                              title="从草稿移除"
                              aria-label="从草稿移除"
                              onClick={() =>
                                confirm('从本草稿移除 ' + f.filename + '？') &&
                                run(filePath(c.id, f), 'DELETE')
                              }
                            >
                              <Trash2 />
                            </button>
                          )}
                        </td>
                      </tr>
                    ))}
                </tbody>
              </table>
            </div>
          ) : (
            <div className="blank">
              <FilePlus2 size={34} />
              <b>还没有文件</b>
              {draft ? '上传第一个本地文件，开始检查数据。' : '此版本暂无文件。'}
            </div>
          )}
          {c.archived && <p className="notice">已归档，恢复后可读取文件。</p>}
        </section>
      )}
      {tab === '数据集卡片' && (
        <section className="surface meta">
          <h2>数据集说明</h2>
          <p>{c.summary || '请补充简介及用途'}</p>
          <dl>
            {Object.entries({
              标识: c.slug,
              主要模态: c.modality,
              任务: c.task,
              来源: c.source,
              授权条件: c.license,
              标签: c.tags,
            }).map(([k, v]) => (
              <div key={k}>
                <dt>{k}</dt>
                <dd>{v || '待填写'}</dd>
              </div>
            ))}
          </dl>
        </section>
      )}
      {tab === '质量检查' && (
        <section className="surface">
          {quality}
          <div className="rulesGrid">
            <div>
              <span className="ruleBadge block">阻断</span>
              <b>Q03 / Q04</b>
              <small>卡片必填项、非空清单与跨文件字节去重，提审与发布前须修复。</small>
            </div>
            <div>
              <span className="ruleBadge warn">提示</span>
              <b>Q05 / Q06</b>
              <small>结构化顶层空值行与文件内重复行，允许带已知限制提交审核。</small>
            </div>
            <div>
              <span className="ruleBadge block">阻断</span>
              <b>Q07</b>
              <small>提审、发布及原件读取时实时核验文件存在性与 SHA-256 摘要。</small>
            </div>
            <div>
              <span className="ruleBadge manual">人工</span>
              <b>Q08</b>
              <small>审核员核对来源真实性、授权适用范围、敏感信息与用途合规性。</small>
            </div>
          </div>
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>文件</th>
                  <th>空值行</th>
                  <th>重复行</th>
                  <th>SHA-256</th>
                </tr>
              </thead>
              <tbody>
                {files.map((f) => (
                  <tr key={f.id}>
                    <td>
                      {f.filename}
                      {dupHashes.has(f.sha256) && <span className="dupTag">内容重复 · Q04</span>}
                    </td>
                    <td>{f.row_count ? f.missing_rows : '—'}</td>
                    <td>{f.row_count ? f.duplicate_rows : '—'}</td>
                    <td className="digest">{f.sha256}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </section>
      )}
      {tab === '操作记录' && <History dataset={c.dataset_id} refresh={refresh} />}
      {modal === 'edit' && <CardForm close={() => setModal('')} finish={() => finish()} card={c} />}
      {modal === 'upload' && <Upload close={() => setModal('')} finish={() => finish()} card={c} />}
      {modal === 'reject' && (
        <Modal
          title="退回修改"
          close={() => {
            setModal('')
            setRejectError('')
          }}
        >
          <form onSubmit={submitReject}>
            <label>
              退回原因 *
              <textarea
                rows={4}
                maxLength={500}
                value={rejectNote}
                onChange={(e) => {
                  setRejectNote(e.target.value)
                  if (rejectError) setRejectError('')
                }}
                placeholder="请说明退回原因（必填，最多 500 字符），如来源说明不全、授权不明确或数据质量问题"
              />
            </label>
            <div className="rejectMeta">
              <small>退回后版本保留为草稿，历次原因记录在审计日志中。</small>
              <small>{rejectNote.length} / 500</small>
            </div>
            {rejectError && <p className="error">{rejectError}</p>}
            <footer>
              <button
                type="button"
                onClick={() => {
                  setModal('')
                  setRejectError('')
                }}
              >
                取消
              </button>
              <button className="primary" disabled={busy}>
                确认退回
              </button>
            </footer>
          </form>
        </Modal>
      )}
      {preview && (
        <Preview rev={c.id} file={preview} close={() => setPreview(undefined)} onDownload={download} />
      )}
    </>
  )
}
