import { useEffect, useMemo, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { ArrowUpDown, ChevronRight, FolderSearch, LogOut, Plus, RefreshCw, RotateCcw, Search } from 'lucide-react'
import {
  api,
  Card,
  date,
  datasetKindLabels,
  DictOptionsMap,
  MeResponse,
  PageResponse,
  RevisionDetail,
  roleLabels,
  setCsrfToken,
  states,
  Workspace,
} from './api'
import { BrandLogo, LoginPage, OAuthConsentPage, TokenPasswordPage } from './auth'
import { CardModal, DatasetDetailPage } from './datasetDetail'
import { DictionaryPage } from './dictionary'
import { GovernancePage } from './governance'
import { TransfersPage } from './transfers'
import { AdminPage } from './admin'
import { SdkHelpPage } from './sdkHelp'
import { HistoryTable, Mark, modalityIcons, Pagination, StateBadge } from './shared'
import './style.css'

type NavTab = 'catalog' | 'governance' | 'transfers' | 'review' | 'dictionary' | 'archive' | 'audit' | 'admin' | 'sdk'

function WorkspaceShell({ me, onLogout, onReloadMe }: { me: MeResponse; onLogout: () => void; onReloadMe: () => void }) {
  const [wsId, setWsId] = useState<number>(me.workspaces[0]?.id || 0)
  const ws: Workspace | undefined = me.workspaces.find((w) => w.id === wsId) || me.workspaces[0]

  const isSuperAdmin = me.user.is_platform_admin
  const isEditor = isSuperAdmin || !!ws?.roles.includes('editor')
  const isReviewer = isSuperAdmin || !!ws?.roles.includes('reviewer')
  const isReader = isSuperAdmin || !!ws?.roles.includes('reader')
  const isDictAdmin = isSuperAdmin || !!ws?.roles.includes('dict_admin')
  const hasDataAccess = isEditor || isReviewer || isReader

  const defaultTab: NavTab = hasDataAccess ? 'catalog' : isDictAdmin ? 'dictionary' : me.user.is_platform_admin ? 'admin' : 'sdk'
  const [nav, setNav] = useState<NavTab>(defaultTab)
  const [datasets, setDatasets] = useState<Card[]>([])
  const [total, setTotal] = useState(0)
  const [counts, setCounts] = useState<Record<string, number>>({})
  const [facetTags, setFacetTags] = useState<string[]>([])
  const [dictOptions, setDictOptions] = useState<DictOptionsMap>({})
  const [detail, setDetail] = useState<RevisionDetail>()
  const [search, setSearch] = useState('')
  const [debouncedSearch, setDebouncedSearch] = useState('')
  const [modality, setModality] = useState('')
  const [categoryFilter, setCategoryFilter] = useState('')
  const [tagFilter, setTagFilter] = useState('')
  const [kindFilter, setKindFilter] = useState('')
  const [stateFilter, setStateFilter] = useState('')
  const [sort, setSort] = useState('updated')
  const [page, setPage] = useState(1)
  const [pageSize, setPageSize] = useState(10)
  const [creating, setCreating] = useState(false)
  const [refreshTick, setRefreshTick] = useState(0)
  const [error, setError] = useState('')

  useEffect(() => {
    const t = setTimeout(() => {
      setDebouncedSearch(search.trim())
      setPage(1)
    }, 200)
    return () => clearTimeout(t)
  }, [search])

  async function loadCatalog(targetWs = ws, overridePage?: number) {
    if (!targetWs || !hasDataAccess) return
    setError('')
    try {
      const effectiveState =
        nav === 'archive' ? 'ARCHIVED' : nav === 'review' ? 'REVIEW' : stateFilter || 'ACTIVE'
      const params = new URLSearchParams({
        state: effectiveState,
        sort,
        page: String(overridePage ?? page),
        page_size: String(pageSize),
      })
      if (debouncedSearch) params.set('q', debouncedSearch)
      if (modality) params.set('modality', modality)
      if (categoryFilter) params.set('category', categoryFilter)
      if (tagFilter) params.set('tag', tagFilter)
      if (kindFilter) params.set('dataset_kind', kindFilter)
      const res = await api<PageResponse<Card>>(`/workspaces/${targetWs.id}/datasets?${params}`)
      setDatasets(res.items)
      setTotal(res.total)
      if (res.counts) setCounts(res.counts)
      if (res.facets?.tags) setFacetTags(res.facets.tags)
      if (res.page !== (overridePage ?? page)) setPage(res.page)
      setRefreshTick((n) => n + 1)
    } catch (e) {
      setError((e as Error).message)
    }
  }

  async function openDataset(did: number, rid?: number) {
    if (!ws) return
    setError('')
    try {
      let revId = rid
      if (!revId) {
        const dsInfo = await api<{ versions: { id: number; number: number; state: string }[] }>(
          `/workspaces/${ws.id}/datasets/${did}`,
        )
        const target =
          isEditor || isReviewer
            ? dsInfo.versions[0]
            : dsInfo.versions.find((v) => v.state === 'PUBLISHED') || dsInfo.versions[0]
        revId = target.id
      }
      const d = await api<RevisionDetail>(`/workspaces/${ws.id}/datasets/${did}/revisions/${revId}`)
      setDetail(d)
      setRefreshTick((n) => n + 1)
      loadCatalog(ws)
    } catch (e) {
      setError((e as Error).message)
    }
  }

  useEffect(() => {
    setDetail(undefined)
    setPage(1)
    if (ws) {
      api<DictOptionsMap>(`/workspaces/${ws.id}/dictionaries/options`).then(setDictOptions).catch(() => {})
    }
  }, [ws?.id])

  useEffect(() => {
    if (ws && hasDataAccess && (nav === 'catalog' || nav === 'review' || nav === 'archive')) {
      loadCatalog(ws)
    }
  }, [ws?.id, nav, stateFilter, debouncedSearch, modality, categoryFilter, tagFilter, kindFilter, sort, page, pageSize])

  const allTagOptions = useMemo(() => {
    const seen = new Set<string>()
    const out: string[] = []
    for (const o of dictOptions.ds_tag || []) {
      const k = o.code.toLowerCase()
      if (!seen.has(k)) {
        seen.add(k)
        out.push(o.code)
      }
    }
    for (const t of facetTags) {
      const k = t.toLowerCase()
      if (!seen.has(k)) {
        seen.add(k)
        out.push(t)
      }
    }
    return out
  }, [dictOptions.ds_tag, facetTags])

  const hasCatalogFilters = !!(search || categoryFilter || kindFilter || modality || tagFilter)

  const roleBadge = isSuperAdmin
    ? roleLabels.platform_admin
    : (ws?.roles || []).map((r) => roleLabels[r]).join(' / ') || '无工作区角色'

  const navItems: { id: NavTab; label: string; show: boolean }[] = [
    { id: 'catalog', label: '数据集目录', show: hasDataAccess },
    { id: 'governance', label: 'AI 治理', show: isEditor || isReviewer },
    { id: 'transfers', label: '我的传输', show: isEditor || isReviewer },
    { id: 'review', label: '待审核', show: isReviewer },
    { id: 'dictionary', label: '数据字典', show: !!ws },
    { id: 'archive', label: '归档库', show: isEditor || isReviewer },
    { id: 'audit', label: '审计日志', show: hasDataAccess || isDictAdmin || me.user.is_platform_admin },
    { id: 'admin', label: '系统管理', show: me.user.is_platform_admin },
    { id: 'sdk', label: '客户端与帮助', show: true },
  ]

  const reviewCount = counts.REVIEW ?? 0
  const matches = datasets

  return (
    <div className="appShell">
      <header className="topBar">
        <div className="topLeft">
          <BrandLogo dark />
          {ws && (
            <>
              <span className="sep">/</span>
              {me.workspaces.length > 1 ? (
                <select
                  aria-label="切换工作区"
                  className="wsSelect"
                  value={ws.id}
                  onChange={(e) => setWsId(Number(e.target.value))}
                >
                  {me.workspaces.map((w) => (
                    <option key={w.id} value={w.id}>
                      {w.name}
                    </option>
                  ))}
                </select>
              ) : (
                <span className="wsName">{ws.name}</span>
              )}
            </>
          )}
          <span className="sep">/</span>
          <span className="crumbCurrent">
            {navItems.find((n) => n.id === nav)?.label}
            {detail ? ` / ${detail.card.slug}` : ''}
          </span>
        </div>
        <div className="topRight">
          <span className="userTag">
            {me.user.display_name === roleBadge ? me.user.display_name : `${me.user.display_name} · ${roleBadge}`}
          </span>
          <button
            className="topIcon"
            aria-label="刷新"
            title="刷新"
            onClick={() => (detail ? openDataset(detail.card.dataset_id, detail.card.id) : loadCatalog())}
          >
            <RefreshCw size={16} />
          </button>
          <button className="topIcon" aria-label="退出登录" title="退出登录" onClick={onLogout}>
            <LogOut size={16} />
          </button>
        </div>
      </header>

      <nav className="subNav">
        {navItems
          .filter((n) => n.show)
          .map((n) => (
            <button
              key={n.id}
              className={nav === n.id ? 'active' : ''}
              onClick={() => {
                setNav(n.id)
                setDetail(undefined)
                setSearch('')
                setDebouncedSearch('')
                setModality('')
                setCategoryFilter('')
                setTagFilter('')
                setKindFilter('')
                setStateFilter('')
                setPage(1)
                if (n.id === 'catalog' || n.id === 'review' || n.id === 'archive') {
                  if (ws) api<DictOptionsMap>(`/workspaces/${ws.id}/dictionaries/options`).then(setDictOptions).catch(() => {})
                }
              }}
            >
              {n.label}
              {n.id === 'review' && reviewCount > 0 && <span className="navBadge">{reviewCount}</span>}
            </button>
          ))}
      </nav>

      <main className="mainWrap">
        {error && <p className="error">{error}</p>}
        {!ws && nav !== 'admin' && nav !== 'sdk' ? (
          <div className="card blank">
            <b>当前账号尚未加入任何工作区</b>
            <span>请联系平台管理员分配工作区与角色。</span>
          </div>
        ) : detail && ws ? (
          <DatasetDetailPage
            key={detail.card.id}
            workspace={ws}
            detail={detail}
            refreshToken={refreshTick}
            onReload={openDataset}
          />
        ) : nav === 'dictionary' && ws ? (
          <DictionaryPage workspaceId={ws.id} canManage={isDictAdmin} />
        ) : nav === 'governance' && ws ? (
          <GovernancePage workspaceId={ws.id} canEdit={isEditor} onOpenDataset={openDataset} />
        ) : nav === 'transfers' && ws ? (
          <TransfersPage workspaceId={ws.id} />
        ) : nav === 'audit' && ws ? (
          <div className="pageStack">
            <div className="pageHead">
              <div>
                <h1>审计日志</h1>
                <p>按角色权限范围追踪身份、字典、上传批次、审核与下载事件。</p>
              </div>
            </div>
            <HistoryTable workspaceId={ws.id} refresh={refreshTick} />
          </div>
        ) : nav === 'admin' ? (
          <AdminPage workspaces={me.workspaces} onWorkspacesChange={onReloadMe} />
        ) : nav === 'sdk' ? (
          <SdkHelpPage workspace={ws} />
        ) : (
          <div className="pageStack">
            <div className="pageHead">
              <div>
                <h1>{nav === 'review' ? '待审核队列' : nav === 'archive' ? '归档库' : '数据集目录'}</h1>
                <p>
                  {nav === 'review'
                    ? '核对提审版本差异、来源、授权与质量结果。'
                    : nav === 'archive'
                      ? '归档后停止所有版本访问，恢复不自动开放已撤回版本。'
                      : isEditor || isReviewer
                        ? '一项数据集只占一行，同时展示工作版与当前发布版。'
                        : '仅展示当前工作区中已发布的可用版本。'}
                </p>
              </div>
              {nav === 'catalog' && isEditor && (
                <button className="primary" onClick={() => setCreating(true)}>
                  <Plus size={16} /> 新建数据集
                </button>
              )}
            </div>

            {nav === 'catalog' && (isEditor || isReviewer) && (
              <nav className="tabs">
                {[
                  ['', '全部', counts.ALL ?? 0],
                  ['DRAFT', '草稿', counts.DRAFT ?? 0],
                  ['REVIEW', '待审核', counts.REVIEW ?? 0],
                  ['PUBLISHED', '已发布', counts.PUBLISHED ?? 0],
                ].map(([val, label, cnt]) => (
                  <button
                    key={String(val)}
                    className={stateFilter === val ? 'active' : ''}
                    onClick={() => {
                      setStateFilter(String(val))
                      setPage(1)
                    }}
                  >
                    {label} <span>{cnt}</span>
                  </button>
                ))}
              </nav>
            )}

            <div className="toolbar">
              <div className="searchBox">
                <Search size={16} />
                <input
                  aria-label="搜索数据集"
                  type="search"
                  placeholder="搜索名称、标识、任务、负责人或标签"
                  value={search}
                  onChange={(e) => setSearch(e.target.value)}
                />
              </div>
              <select
                aria-label="分类"
                value={categoryFilter}
                onChange={(e) => {
                  setCategoryFilter(e.target.value)
                  setPage(1)
                }}
              >
                <option value="">全部分类</option>
                {(dictOptions.ds_category || []).map((o) => (
                  <option key={o.code} value={o.code}>{o.label}</option>
                ))}
              </select>
              <select
                aria-label="形态"
                value={kindFilter}
                onChange={(e) => {
                  setKindFilter(e.target.value)
                  setPage(1)
                }}
              >
                <option value="">全部形态</option>
                {(dictOptions.ds_kind || []).map((o) => (
                  <option key={o.code} value={o.code}>{o.label}</option>
                ))}
              </select>
              <select
                aria-label="模态"
                value={modality}
                onChange={(e) => {
                  setModality(e.target.value)
                  setPage(1)
                }}
              >
                <option value="">全部模态</option>
                {(dictOptions.ds_modality?.length
                  ? dictOptions.ds_modality.map((o) => o.code)
                  : Object.keys(modalityIcons)
                ).map((m) => (
                  <option key={m}>{m}</option>
                ))}
              </select>
              <select
                aria-label="标签"
                value={tagFilter}
                onChange={(e) => {
                  setTagFilter(e.target.value)
                  setPage(1)
                }}
              >
                <option value="">全部标签</option>
                {allTagOptions.map((t) => (
                  <option key={t} value={t}>{t}</option>
                ))}
              </select>
              <div className="sortBox">
                <ArrowUpDown size={15} />
                <select
                  aria-label="排序"
                  value={sort}
                  onChange={(e) => {
                    setSort(e.target.value)
                    setPage(1)
                  }}
                >
                  <option value="updated">最近更新</option>
                  <option value="title">名称排序</option>
                  <option value="rows">行数最多</option>
                </select>
              </div>
              {hasCatalogFilters && (
                <button
                  type="button"
                  className="compactBtn"
                  onClick={() => {
                    setSearch('')
                    setDebouncedSearch('')
                    setCategoryFilter('')
                    setKindFilter('')
                    setModality('')
                    setTagFilter('')
                    setPage(1)
                  }}
                >
                  <RotateCcw size={13} /> 重置
                </button>
              )}
            </div>

            <section className="card">
              <div className="scroll">
                <table className="catalog">
                  <thead>
                    <tr>
                      <th>数据集</th>
                      <th>模态 / 任务</th>
                      <th>文件 / 结构化行</th>
                      <th>工作版 / 发布版</th>
                      <th>负责人</th>
                      <th>更新时间</th>
                      <th />
                    </tr>
                  </thead>
                  <tbody>
                    {matches.map((c) => (
                      <tr key={c.dataset_id} className="clickable" onClick={() => openDataset(c.dataset_id)}>
                        <td>
                          <div className="datasetCell">
                            <Mark kind={c.modality} />
                            <div>
                              <b>
                                {c.title}
                                {c.dataset_kind && c.dataset_kind !== 'RAW' && (
                                  <span className={`kindBadge ${c.dataset_kind}`}>
                                    {datasetKindLabels[c.dataset_kind] || c.dataset_kind}
                                  </span>
                                )}
                              </b>
                              <small>{c.slug}</small>
                              {c.tags && (
                                <div>
                                  {c.tags.split(/[,，]/).map((t) => t.trim()).filter(Boolean).slice(0, 3).map((t) => (
                                    <span key={t} className="tagBadge">{t}</span>
                                  ))}
                                </div>
                              )}
                            </div>
                          </div>
                        </td>
                        <td>
                          {c.category ? `${c.category} · ${c.modality}` : c.modality}
                          <small>{c.task || '待填写'}</small>
                        </td>
                        <td>
                          {c.files} 个
                          <small>{c.rows.toLocaleString()} 行</small>
                        </td>
                        <td>
                          <StateBadge state={c.state} archived={c.archived} />{' '}
                          <span className="muted">v{c.number}</span>
                          {c.published_number && c.published_number !== c.number && (
                            <small>发布版 v{c.published_number}</small>
                          )}
                        </td>
                        <td>{c.owner_name}</td>
                        <td className="nowrap">{date(c.updated_at)}</td>
                        <td>
                          <ChevronRight size={16} />
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              {matches.length ? (
                <Pagination
                  page={page}
                  pageSize={pageSize}
                  total={total}
                  unit="个数据集"
                  onChange={(nextPage, nextSize) => {
                    setPage(nextSize !== pageSize ? 1 : nextPage)
                    setPageSize(nextSize)
                  }}
                />
              ) : (
                <div className="blank">
                  <FolderSearch size={36} />
                  <b>{hasCatalogFilters || (nav === 'catalog' && stateFilter) ? '未找到匹配项' : '这里还没有数据集'}</b>
                  <span>
                    {hasCatalogFilters || (nav === 'catalog' && stateFilter)
                      ? '试试其他关键词或筛选条件。'
                      : nav === 'catalog' && isEditor
                        ? '新建一个数据集开始治理与发布。'
                        : nav === 'review'
                          ? '当前没有待审核版本。'
                          : nav === 'archive'
                            ? '当前没有已归档数据集。'
                            : '暂无已发布数据集。'}
                  </span>
                </div>
              )}
            </section>
          </div>
        )}
      </main>

      {creating && ws && (
        <CardModal
          workspaceId={ws.id}
          close={() => setCreating(false)}
          saved={(did, rid) => {
            setCreating(false)
            openDataset(did, rid)
          }}
        />
      )}
    </div>
  )
}

function App() {
  const [me, setMe] = useState<MeResponse>()
  const [loading, setLoading] = useState(true)
  const params = new URLSearchParams(window.location.search)
  const activateToken = params.get('activate')
  const resetToken = params.get('reset')
  const isOAuthCli = params.get('oauth_cli') === '1'

  async function refreshMe() {
    try {
      const res = await api<MeResponse>('/me')
      setCsrfToken(res.csrf_token)
      setMe(res)
    } catch {
      setMe(undefined)
    } finally {
      setLoading(false)
    }
  }

  useEffect(() => {
    refreshMe()
  }, [])

  if (activateToken) {
    return (
      <TokenPasswordPage
        mode="activate"
        token={activateToken}
        onDone={() => {
          window.location.href = '/'
        }}
      />
    )
  }

  if (resetToken) {
    return (
      <TokenPasswordPage
        mode="reset"
        token={resetToken}
        onDone={() => {
          window.location.href = '/'
        }}
      />
    )
  }

  if (loading) {
    return <main className="centerShell">加载中…</main>
  }

  if (!me) {
    return <LoginPage onSuccess={setMe} />
  }

  if (isOAuthCli) {
    return (
      <OAuthConsentPage
        workspaces={me.workspaces}
        params={params}
        onCancel={() => {
          window.location.href = '/'
        }}
      />
    )
  }

  return (
    <WorkspaceShell
      me={me}
      onReloadMe={refreshMe}
      onLogout={async () => {
        try {
          await api('/auth/logout', 'POST', {})
        } catch {}
        setCsrfToken('')
        setMe(undefined)
      }}
    />
  )
}

createRoot(document.getElementById('root')!).render(<App />)
