import { useEffect, useMemo, useRef, useState } from 'react'
import { RotateCcw, Search, X } from 'lucide-react'
import { api, Card, datasetKindLabels, DictOptionsMap, modalityClass, PageResponse } from './api'
import { modalityIcons, Pagination } from './shared'

export function DatasetPicker({
  workspaceId,
  options,
  selectedIds,
  onChange,
  initialCards,
  defaultPageSize = 8,
  compact = false,
  refreshKey = 0,
}: {
  workspaceId: number
  options: DictOptionsMap
  selectedIds: number[]
  onChange: (ids: number[], cards: Card[]) => void
  initialCards?: Card[]
  defaultPageSize?: number
  compact?: boolean
  refreshKey?: number
}) {
  const [search, setSearch] = useState('')
  const [debouncedSearch, setDebouncedSearch] = useState('')
  const [category, setCategory] = useState('')
  const [modality, setModality] = useState('')
  const [tag, setTag] = useState('')
  const [kind, setKind] = useState('')
  const [sort, setSort] = useState('updated')
  const [page, setPage] = useState(1)
  const [pageSize, setPageSize] = useState(defaultPageSize)

  const [items, setItems] = useState<Card[]>([])
  const [total, setTotal] = useState(0)
  const [facetTags, setFacetTags] = useState<string[]>([])
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')

  const cacheRef = useRef<Map<number, Card>>(new Map())

  useEffect(() => {
    if (!initialCards?.length) return
    for (const c of initialCards) {
      cacheRef.current.set(c.dataset_id, c)
    }
  }, [initialCards])

  useEffect(() => {
    const t = setTimeout(() => {
      setDebouncedSearch(search.trim())
      setPage(1)
    }, 200)
    return () => clearTimeout(t)
  }, [search])

  useEffect(() => {
    let active = true
    setLoading(true)
    setError('')
    const params = new URLSearchParams({
      state: 'ACTIVE',
      sort,
      page: String(page),
      page_size: String(pageSize),
    })
    if (debouncedSearch) params.set('q', debouncedSearch)
    if (category) params.set('category', category)
    if (modality) params.set('modality', modality)
    if (tag) params.set('tag', tag)
    if (kind) params.set('dataset_kind', kind)

    api<PageResponse<Card>>(`/workspaces/${workspaceId}/datasets?${params}`)
      .then((res) => {
        if (!active) return
        for (const c of res.items) {
          cacheRef.current.set(c.dataset_id, c)
        }
        setItems(res.items)
        setTotal(res.total)
        setFacetTags(res.facets?.tags || [])
        if (res.page !== page) setPage(res.page)
      })
      .catch((e) => {
        if (active) setError((e as Error).message)
      })
      .finally(() => {
        if (active) setLoading(false)
      })
    return () => {
      active = false
    }
  }, [workspaceId, debouncedSearch, category, modality, tag, kind, sort, page, pageSize, refreshKey])

  const allTagOptions = useMemo(() => {
    const seen = new Set<string>()
    const out: string[] = []
    for (const opt of options.ds_tag || []) {
      const k = opt.code.toLowerCase()
      if (!seen.has(k)) {
        seen.add(k)
        out.push(opt.code)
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
  }, [options.ds_tag, facetTags])

  const modalityOptions = useMemo(
    () =>
      options.ds_modality?.length
        ? options.ds_modality.map((o) => ({ value: o.code, label: o.label }))
        : Object.keys(modalityIcons).map((m) => ({ value: m, label: m })),
    [options.ds_modality],
  )

  const hasFilters = !!(search || category || modality || tag || kind)

  function emit(nextIds: number[]) {
    const cards = nextIds
      .map((id) => cacheRef.current.get(id))
      .filter((x): x is Card => !!x)
    onChange(nextIds, cards)
  }

  function toggleOne(did: number) {
    emit(selectedIds.includes(did) ? selectedIds.filter((x) => x !== did) : [...selectedIds, did])
  }

  function resetFilters() {
    setSearch('')
    setDebouncedSearch('')
    setCategory('')
    setModality('')
    setTag('')
    setKind('')
    setSort('updated')
    setPage(1)
  }

  const pageIds = items.map((d) => d.dataset_id)
  const allPageSelected = pageIds.length > 0 && pageIds.every((id) => selectedIds.includes(id))

  function toggleCurrentPage() {
    if (allPageSelected) {
      emit(selectedIds.filter((id) => !pageIds.includes(id)))
    } else {
      const merged = [...selectedIds]
      for (const id of pageIds) {
        if (!merged.includes(id)) merged.push(id)
      }
      emit(merged)
    }
  }

  return (
    <div className={`dsPicker${compact ? ' compact' : ''}`}>
      <div className="dsPickerFilters">
        <div className="dsPickerSearchRow">
          <div className="searchBox dsPickerSearch">
            <Search size={15} />
            <input
              aria-label="筛选源数据集名称"
              type="search"
              placeholder="模糊搜索名称、标识、任务、说明或标签…"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
            />
          </div>
          {hasFilters && (
            <button type="button" className="compactBtn" onClick={resetFilters}>
              <RotateCcw size={13} /> 重置筛选
            </button>
          )}
        </div>
        <div className="dsPickerFilterRow">
          <select
            aria-label="按分类筛选源数据集"
            value={category}
            onChange={(e) => {
              setCategory(e.target.value)
              setPage(1)
            }}
          >
            <option value="">全部分类</option>
            {(options.ds_category || []).map((o) => (
              <option key={o.code} value={o.code}>{o.label}</option>
            ))}
          </select>
          <select
            aria-label="按模态筛选源数据集"
            value={modality}
            onChange={(e) => {
              setModality(e.target.value)
              setPage(1)
            }}
          >
            <option value="">全部模态</option>
            {modalityOptions.map((o) => (
              <option key={o.value} value={o.value}>{o.label}</option>
            ))}
          </select>
          <select
            aria-label="按标签筛选源数据集"
            value={tag}
            onChange={(e) => {
              setTag(e.target.value)
              setPage(1)
            }}
          >
            <option value="">全部标签</option>
            {allTagOptions.map((t) => (
              <option key={t} value={t}>{t}</option>
            ))}
          </select>
          <select
            aria-label="按形态筛选源数据集"
            value={kind}
            onChange={(e) => {
              setKind(e.target.value)
              setPage(1)
            }}
          >
            <option value="">全部形态</option>
            {(options.ds_kind || []).map((o) => (
              <option key={o.code} value={o.code}>{o.label}</option>
            ))}
          </select>
        </div>
      </div>

      <div className="dsPickerSelectedBar">
        <div className="inline" style={{ gap: 8, flexWrap: 'wrap' }}>
          <span className="pill neutral">已选 {selectedIds.length} 项</span>
          {items.length > 0 && (
            <button type="button" className="textLink" onClick={toggleCurrentPage}>
              {allPageSelected ? '取消本页' : '本页全选'}
            </button>
          )}
          {selectedIds.length > 0 && (
            <button type="button" className="textLink" onClick={() => emit([])}>
              清空已选
            </button>
          )}
        </div>
        {selectedIds.length > 0 && (
          <div className="dsPickerChips">
            {selectedIds.slice(0, 8).map((id) => {
              const card = cacheRef.current.get(id)
              return (
                <span key={id} className="dsPickerChip">
                  <span>{card?.title || `#${id}`}</span>
                  <button
                    type="button"
                    aria-label={`移除已选 ${card?.title || id}`}
                    onClick={() => toggleOne(id)}
                  >
                    <X size={12} />
                  </button>
                </span>
              )
            })}
            {selectedIds.length > 8 && (
              <span className="metaPill">+{selectedIds.length - 8} 项</span>
            )}
          </div>
        )}
      </div>

      {error && <p className="error">{error}</p>}

      <div className="fieldChecklist dsPickerList">
        {loading && !items.length ? (
          <div className="dsPickerEmpty">加载数据集中…</div>
        ) : items.length ? (
          items.map((d) => {
            const tags = (d.tags || '')
              .split(/[,，]/)
              .map((t) => t.trim())
              .filter(Boolean)
            return (
              <label key={d.dataset_id} className={`checkLine dsPickerRow${selectedIds.includes(d.dataset_id) ? ' checked' : ''}`}>
                <input
                  type="checkbox"
                  checked={selectedIds.includes(d.dataset_id)}
                  onChange={() => toggleOne(d.dataset_id)}
                />
                <div className="dsPickerRowBody">
                  <div className="dsPickerRowMain">
                    <b>{d.title}</b>
                    {d.dataset_kind && d.dataset_kind !== 'RAW' && (
                      <span className={`kindBadge ${d.dataset_kind}`} style={{ marginLeft: 0 }}>
                        {datasetKindLabels[d.dataset_kind] || d.dataset_kind}
                      </span>
                    )}
                    <span className={`modalityBadge ${modalityClass(d.modality)}`}>{d.modality}</span>
                    {d.category && <span className="metaPill cat">{d.category}</span>}
                  </div>
                  <div className="dsPickerRowMeta">
                    <code>{d.slug}</code>
                    <span>{d.files} 文件 / {d.rows.toLocaleString()} 行</span>
                    {tags.slice(0, 4).map((t) => (
                      <button
                        key={t}
                        type="button"
                        className="tagBadge dsPickerTagBtn"
                        title={`按标签「${t}」筛选`}
                        onClick={(e) => {
                          e.preventDefault()
                          e.stopPropagation()
                          setTag(t)
                          setPage(1)
                        }}
                      >
                        {t}
                      </button>
                    ))}
                    {tags.length > 4 && <span className="muted">+{tags.length - 4}</span>}
                  </div>
                </div>
              </label>
            )
          })
        ) : (
          <div className="dsPickerEmpty">
            <span>{hasFilters ? '未找到符合筛选条件的源数据集' : '当前工作区暂无可用源数据集，请先上传数据。'}</span>
            {hasFilters && (
              <button type="button" className="compactBtn" onClick={resetFilters}>
                清除筛选
              </button>
            )}
          </div>
        )}
      </div>

      <Pagination
        compact
        page={page}
        pageSize={pageSize}
        total={total}
        pageSizeOptions={compact ? [6, 10, 20] : [6, 8, 12, 20]}
        unit="个数据集"
        onChange={(nextPage, nextSize) => {
          setPage(nextSize !== pageSize ? 1 : nextPage)
          setPageSize(nextSize)
        }}
      />
    </div>
  )
}
