export type Actor = { name: string; role: 'editor' | 'reviewer' | 'reader' }
export type Version = { id: number; number: number; state: 'DRAFT' | 'REVIEW' | 'PUBLISHED' }
export type Metadata = {
  title: string
  slug: string
  modality: string
  task: string
  summary: string
  license: string
  source: string
  tags: string
}
export type Card = Metadata &
  Version & {
    owner_name: string
    dataset_id: number
    archived: boolean
    updated_at: string
    note: string
    files: number
    bytes: number
    rows: number
    missing_rows: number
    duplicate_rows: number
  }
export type Asset = {
  id: string
  filename: string
  kind: string
  subset: string
  split: string
  sha256: string
  bytes: number
  row_count: number
  missing_rows: number
  duplicate_rows: number
}
export type Detail = { card: Card; versions: Version[]; files: Asset[]; blockers: string[] }
export type Event = {
  id: number
  actor: string
  slug: string
  number: number | null
  action: string
  detail: string
  happened_at: string
}
export const roles = { editor: '数据编辑', reviewer: '审核员', reader: '数据读者' }
export const states = { DRAFT: '草稿', REVIEW: '待审核', PUBLISHED: '已发布' }
export const actions: Record<string, string> = {
  create: '创建数据集',
  edit: '编辑卡片',
  upload: '上传文件',
  unlink: '移除文件',
  submit: '提交审核',
  publish: '审核发布',
  reject: '退回修改',
  fork: '派生新版本',
  archive: '归档',
  restore: '恢复',
  access: '读取原件',
  preview: '预览记录',
}
export const empty: Metadata = {
  title: '',
  slug: '',
  modality: '表格',
  task: '',
  summary: '',
  license: '',
  source: '',
  tags: '',
}
export const size = (bytes: number) =>
  bytes < 1024
    ? bytes + ' B'
    : bytes < 1048576
      ? (bytes / 1024).toFixed(1) + ' KiB'
      : (bytes / 1048576).toFixed(1) + ' MiB'
export const date = (value: string) =>
  new Date(value).toLocaleString('zh-CN', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  })
export async function api<T = void>(path: string, method = 'GET', body?: unknown, key?: string): Promise<T> {
  const headers = new Headers({ Authorization: 'Bearer ' + (key ?? sessionStorage.getItem('dg') ?? '') })
  if (body && !(body instanceof FormData)) headers.set('Content-Type', 'application/json')
  const res = await fetch('/api' + path, {
    headers,
    method,
    body: body instanceof FormData ? body : JSON.stringify(body),
  })
  if (!res.ok) {
    const detail = await res.json().catch(() => null)
    if (res.status === 401 && !key) {
      sessionStorage.removeItem('dg')
      window.location.reload()
    }
    throw new Error(detail?.message || '请求失败（' + res.status + '），请检查输入或刷新页面')
  }
  if (path.endsWith('/content')) return (await res.blob()) as T
  const text = await res.text()
  return (text ? JSON.parse(text) : undefined) as T
}
export const filePath = (version: number, asset: Asset) => '/versions/' + version + '/files/' + asset.id
