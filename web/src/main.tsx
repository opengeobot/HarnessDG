import { FormEvent, useEffect, useRef, useState } from 'react'
import { createRoot } from 'react-dom/client'
import {
  Archive,
  ArrowRight,
  ArrowUpDown,
  ChevronRight,
  CircleCheck,
  Database,
  FolderSearch,
  History as Clock,
  KeyRound,
  Layers3,
  LogOut,
  Plus,
  RefreshCw,
  Search,
  ShieldCheck,
} from 'lucide-react'
import { Actor, api, Card, date, Detail, roles, states } from './api'
import { CardForm } from './forms'
import { History, icons, Mark, State } from './shared'
import { Dataset } from './detail'
import './style.css'

function Logo() {
  return (
    <div className="logo">
      <span>
        <Layers3 size={23} />
      </span>
      Harness<span>DG</span>
    </div>
  )
}

function Login({ enter }: { enter: (user: Actor) => void }) {
  const [key, setKey] = useState('')
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  async function login(e: FormEvent) {
    e.preventDefault()
    setError('')
    setBusy(true)
    try {
      const account = await api<Actor>('/me', 'GET', undefined, key.trim())
      sessionStorage.setItem('dg', key.trim())
      enter(account)
    } catch (e) {
      setError((e as Error).message)
      setBusy(false)
    }
  }
  return (
    <main className="login">
      <div className="art">
        <Logo />
        <div>
          <div className="eyebrow">DATASET WORKSPACE</div>
          <h1>数据集管理与治理</h1>
          <p>管理多模态文件，检查数据质量，追溯每一次发布。</p>
        </div>
        <svg viewBox="0 0 660 350" aria-hidden="true">
          <defs>
            <linearGradient id="hue">
              <stop stopColor="#a8fff1" />
              <stop offset="1" stopColor="#779cff" />
            </linearGradient>
          </defs>
          {Array.from({ length: 34 }, (_, i) => (
            <path
              key={i}
              d={
                'M -30 ' +
                (92 + i * 5) +
                ' Q 88 ' +
                (40 + i * 8) +
                ' 246 ' +
                (124 + i * 4) +
                ' T 493 ' +
                (108 - i * 2) +
                ' T 690 ' +
                (130 + i * 6)
              }
              stroke="url(#hue)"
              opacity={1 - i / 44}
              fill="none"
              strokeWidth="1.25"
            />
          ))}
        </svg>
        <div className="serial">HARNESSDG　 /　01</div>
      </div>
      <div className="sign">
        <form onSubmit={login}>
          <div className="key">
            <KeyRound size={24} />
          </div>
          <h1>进入工作区</h1>
          <p>使用个人访问密钥登录本地数据平台。</p>
          <label>
            访问密钥
            <input
              type="password"
              autoComplete="current-password"
              placeholder="输入访问密钥"
              required
              value={key}
              onChange={(e) => setKey(e.target.value)}
            />
          </label>
          {error && <p className="error">{error}</p>}
          <button className="primary" disabled={busy}>
            {busy ? '正在登录…' : (
              <>
                登录 <ArrowRight />
              </>
            )}
          </button>
          <small>首次部署时，管理员可在项目的 .env 文件中查看密钥。退出登录后将清除本页凭据。</small>
        </form>
      </div>
    </main>
  )
}

const nav = { 数据集目录: Database, 待审核: ShieldCheck, 归档库: Archive, 审计日志: Clock }
type Page = keyof typeof nav
function Workspace({ actor, exit }: { actor: Actor; exit: () => void }) {
  const [page, setPage] = useState<Page>('数据集目录')
  const [list, setList] = useState<Card[]>()
  const [detail, setDetail] = useState<Detail>()
  const [search, setSearch] = useState('')
  const [kind, setKind] = useState('')
  const [state, setState] = useState('')
  const [sort, setSort] = useState('最近更新')
  const [creating, setCreating] = useState(false)
  const [error, setError] = useState('')
  const [refresh, setRefresh] = useState(0)
  const request = useRef(0)
  const reader = actor.role === 'reader'
  async function load(id?: number, version?: number) {
    const n = ++request.current
    setCreating(false)
    setError('')
    try {
      const [items, view] = await Promise.all([
        api<Card[]>('/datasets'),
        id ? api<Detail>('/datasets/' + id + (version ? '?version=' + version : '')) : undefined,
      ])
      if (n !== request.current) return
      setList(items)
      setDetail(view)
      setRefresh(n)
    } catch (e) {
      if (n === request.current) {
        setError((e as Error).message)
        setDetail(undefined)
      }
    }
  }
  useEffect(() => {
    load()
  }, [])
  function go(next: Page) {
    setPage(next)
    setSearch('')
    setKind('')
    setState('')
    setDetail(undefined)
    load()
  }
  const selected = (list || []).filter((c) =>
    page === '归档库' ? c.archived : !c.archived && (page !== '待审核' || c.state === 'REVIEW'),
  )
  const matches = selected.filter(
    (c) =>
      (!state || state === c.state) &&
      (!kind || kind === c.modality) &&
      [c.title, c.slug, c.task, c.owner_name, c.tags]
        .join(' ')
        .toLowerCase()
        .includes(search.trim().toLowerCase()),
  )
  if (sort === '名称排序') matches.sort((a, b) => a.title.localeCompare(b.title, 'zh'))
  if (sort === '行数最多') matches.sort((a, b) => b.rows - a.rows)
  const reviews = list?.filter((c) => !c.archived && c.state === 'REVIEW').length || 0
  return (
    <div className="shell">
      <aside>
        <Logo />
        <nav>
          <small>工作空间</small>
          {(Object.keys(nav) as Page[])
            .filter((t) => !reader || t === '数据集目录')
            .map((t) => {
              const Icon = nav[t]
              return (
                <button className={t === page ? 'active' : ''} key={t} onClick={() => go(t)}>
                  <Icon />
                  {t}
                  {t === '待审核' && reviews > 0 && <span>{reviews}</span>}
                </button>
              )
            })}
        </nav>
        <div className="identity">
          <div className="avatar">{actor.name[0].toUpperCase()}</div>
          <div>
            <b>{actor.name}</b>
            <small>{roles[actor.role]}</small>
          </div>
          <button className="icon" onClick={exit} title="退出登录" aria-label="退出登录">
            <LogOut />
          </button>
        </div>
      </aside>
      <div className="workspace">
        <header>
          <button className="link" onClick={() => go(page)}>
            {page}
          </button>
          {detail && (
            <>
              <ChevronRight />
              <span>{detail.card.slug}</span>
            </>
          )}
          <div className="local">
            <CircleCheck /> 本地存储
          </div>
          <button
            className="icon"
            aria-label="刷新"
            title="刷新"
            onClick={() => load(detail?.card.dataset_id, detail?.card.number)}
          >
            <RefreshCw />
          </button>
        </header>
        <main className="content">
          {error && <p className="error">{error}</p>}
          {detail ? (
            <Dataset key={detail.card.id} refresh={refresh} data={detail} actor={actor} load={load} />
          ) : (
            <>
              <div className="heading">
                <div>
                  <h1>{page}</h1>
                  <p>
                    {page === '审计日志'
                      ? '追踪数据变更、版本审核与文件访问。'
                      : page === '归档库'
                        ? '归档后暂停文件访问，恢复后沿用原有版本。'
                        : page === '待审核'
                          ? '查看提审版本，核对质量与使用授权。'
                          : reader
                            ? '仅展示可用数据集的最新发布版本。'
                            : '管理工作区中的数据集、文件与版本。'}
                  </p>
                </div>
                {actor.role === 'editor' && page === '数据集目录' && (
                  <button className="primary" onClick={() => setCreating(true)}>
                    <Plus />
                    新建数据集
                  </button>
                )}
              </div>
              {page === '审计日志' ? (
                <History refresh={refresh} />
              ) : (
                <>
                  {!reader && page === '数据集目录' && (
                    <nav className="tabs">
                      {Object.entries({ '': '全部', ...states }).map(([value, title]) => (
                        <button
                          key={value}
                          className={state === value ? 'active' : ''}
                          onClick={() => setState(value)}
                        >
                          {title}
                          <span>{selected.filter((c) => !value || c.state === value).length}</span>
                        </button>
                      ))}
                    </nav>
                  )}
                  <div className="tools">
                    <div className="search">
                      <Search />
                      <input
                        aria-label="搜索数据集"
                        type="search"
                        placeholder="搜索名称、标识、任务、负责人或标签"
                        value={search}
                        onChange={(e) => setSearch(e.target.value)}
                      />
                    </div>
                    <select aria-label="模态" value={kind} onChange={(e) => setKind(e.target.value)}>
                      <option value="">全部模态</option>
                      {Object.keys(icons).map((k) => (
                        <option key={k}>{k}</option>
                      ))}
                    </select>
                    <div className="sort">
                      <ArrowUpDown />
                      <select aria-label="排序" value={sort} onChange={(e) => setSort(e.target.value)}>
                        <option>最近更新</option>
                        <option>名称排序</option>
                        <option>行数最多</option>
                      </select>
                    </div>
                  </div>
                  <section className="surface">
                    <div className="scroll">
                      <table className="catalog">
                        <thead>
                          <tr>
                            <th>数据集</th>
                            <th>模态 / 任务</th>
                            <th>文件 / 结构化行</th>
                            <th>版本状态</th>
                            <th>负责人</th>
                            <th>更新时间</th>
                            <th />
                          </tr>
                        </thead>
                        <tbody>
                          {matches.map((c) => (
                            <tr key={c.id} onClick={() => load(c.dataset_id)}>
                              <td>
                                <button className="item">
                                  <Mark kind={c.modality} />
                                  <div>
                                    <b>{c.title}</b>
                                    <small>{c.slug}</small>
                                  </div>
                                </button>
                              </td>
                              <td>
                                {c.modality}
                                <small>{c.task || '待填写'}</small>
                              </td>
                              <td>
                                {c.files} 个<small>{c.rows.toLocaleString()} 行</small>
                              </td>
                              <td>
                                <State card={c} /> <span className="ver">v{c.number}</span>
                              </td>
                              <td>{c.owner_name}</td>
                              <td>{date(c.updated_at)}</td>
                              <td>
                                <ChevronRight />
                              </td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                    {matches.length ? (
                      <div className="total">共 {matches.length} 个数据集</div>
                    ) : (
                      <div className="blank">
                        <FolderSearch size={38} />
                        <b>
                          {!list ? '正在读取目录…' : selected.length ? '未找到匹配项' : '这里还没有数据集'}
                        </b>
                        {selected.length
                          ? '试试其他关键词或筛选条件。'
                          : page === '数据集目录' && actor.role === 'editor'
                            ? '新建一个数据集，上传本地文件并提交审核。'
                            : page === '数据集目录' && actor.role === 'reader'
                              ? '暂无已发布数据集，请等待数据编辑与审核员发布。'
                              : page === '数据集目录'
                                ? '当前工作区尚无数据集，可等待数据编辑创建并提交。'
                                : page === '待审核'
                                  ? '当前没有待审核版本。'
                                  : page === '归档库'
                                    ? '当前没有已归档数据集。'
                                    : ''}
                      </div>
                    )}
                  </section>
                </>
              )}
            </>
          )}
        </main>
      </div>
      {creating && <CardForm close={() => setCreating(false)} finish={load} />}
    </div>
  )
}
function App() {
  const [actor, setActor] = useState<Actor>()
  useEffect(() => {
    if (sessionStorage.getItem('dg'))
      api<Actor>('/me')
        .then(setActor)
        .catch(() => sessionStorage.removeItem('dg'))
  }, [])
  if (!actor) return <Login enter={setActor} />
  return (
    <Workspace
      actor={actor}
      exit={() => {
        sessionStorage.removeItem('dg')
        setActor(undefined)
      }}
    />
  )
}
createRoot(document.getElementById('root')!).render(<App />)
