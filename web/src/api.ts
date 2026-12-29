export type UserInfo = {
  id: number
  username: string
  display_name: string
  is_platform_admin: boolean
  client_type?: string
}

export type WorkspaceRole = 'dict_admin' | 'editor' | 'reviewer' | 'reader'

export type Workspace = {
  id: number
  code: string
  name: string
  description: string
  roles: WorkspaceRole[]
}

export type MeResponse = {
  user: UserInfo
  workspaces: Workspace[]
  csrf_token: string
}

export type RevisionSummary = {
  id: number
  number: number
  state: 'DRAFT' | 'REVIEW' | 'PUBLISHED' | 'WITHDRAWN'
  generation: number
  parent_revision_id?: number | null
}

export type Card = {
  id: number
  dataset_id: number
  workspace_id: number
  slug: string
  owner_name: string
  owner_id?: number
  archived: boolean
  default_revision_id?: number | null
  dataset_kind?: 'RAW' | 'DERIVED' | 'MASTER_DATA'
  master_domain?: string
  entity_key_field?: string
  number: number
  state: 'DRAFT' | 'REVIEW' | 'PUBLISHED' | 'WITHDRAWN'
  generation: number
  title: string
  modality: string
  category?: string
  task: string
  summary: string
  readme_md?: string
  source: string
  license: string
  tags: string
  note: string
  change_summary: string
  withdraw_reason: string
  spec_digest: string
  manifest_digest: string
  schema_version_id?: number | null
  spec_snapshot?: Record<string, unknown>
  updated_at: string
  files: number
  bytes: number
  rows: number
  missing_rows: number
  duplicate_rows: number
  samples: number
  upstream_count?: number
  downstream_count?: number
  published_number?: number | null
  published_revision_id?: number | null
}

export type DictOption = {
  code: string
  label: string
  aliases?: string
  description?: string
  sort_order: number
}

export type DictOptionsMap = Record<string, DictOption[]>

export type LineageEdge = {
  id: number
  dataset_id: number
  revision_id?: number | null
  slug: string
  title: string
  dataset_kind?: string
  master_domain?: string
  version_number?: number | null
  relation_type: 'DERIVED_FROM' | 'MASTER_ENTITY_MERGE'
  transform_summary: string
  job_code?: string | null
  job_name?: string | null
  created_at: string
}

export type LineageInfo = {
  dataset_id: number
  upstream: LineageEdge[]
  downstream: LineageEdge[]
}

export type GovernanceProvider = {
  key: string
  display_name: string
  description: string
  supported_job_types: ('DERIVED_DATASET' | 'MASTER_DATA')[]
  config_schema: Record<string, string>
}

export type GovernanceJob = {
  id: string
  code: string
  job_type: 'DERIVED_DATASET' | 'MASTER_DATA'
  name: string
  description: string
  state: 'DRAFT' | 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED'
  provider_key: string
  source_inputs: { dataset_id: number; revision_id: number; slug: string; title: string; version_number: number }[]
  target_dataset_id?: number | null
  target_revision_id?: number | null
  target_slug?: string | null
  target_version?: number | null
  target_state?: string | null
  master_domain: string
  entity_key_field: string
  master_model_id?: number | null
  master_model_version_id?: number | null
  master_model_name?: string | null
  master_model_code?: string | null
  master_model_version?: number | null
  skill_id?: number | null
  skill_name?: string | null
  skill_code?: string | null
  ai_prompt?: string
  pipeline_spec?: Record<string, unknown>
  source_modalities?: string[]
  etl_steps?: EtlStep[]
  output_format?: string
  quality_score?: number | null
  quality_report?: {
    before_quality?: QualityScoreCard
    after_quality?: QualityScoreCard
    quality_delta?: number
    step_metrics?: StepMetric[]
    quality_gate?: { passed: boolean; summary: string; checks: { key: string; label: string; passed: boolean; detail: string }[]; mdm_conformance?: { attribute: string; required: boolean; non_null: number; null_rate: number; status: string }[] }
    curated_asset_count?: number
    rejected_count?: number
  }
  result_summary: Record<string, unknown>
  execution_log?: { step: string; status: string; detail: string; at?: string }[]
  run_count?: number
  error_message: string
  creator_name: string
  created_at: string
  finished_at?: string | null
}

export type LlmStatus = {
  configured: boolean
  base_url: string
  model: string
  api_key_masked: string
  timeout_sec: number
}

export type LlmTestResult = LlmStatus & {
  ok: boolean
  resolved_model?: string
  latency_ms?: number
  reply_preview?: string
  error?: string
}

export type GenerateReadmeResult = {
  readme_md: string
  model: string
  latency_ms: number
  llm_used: boolean
  fallback_reason?: string
}

export type MasterModelAttribute = {
  name: string
  label: string
  data_type: 'string' | 'integer' | 'float' | 'boolean' | 'date' | 'datetime' | 'json'
  is_key: boolean
  required: boolean
  dict_code: string
  aliases: string[]
  description: string
}

export type MasterDataModelVersion = {
  id: number
  model_id: number
  version: number
  state: 'DRAFT' | 'PUBLISHED' | 'DEPRECATED'
  entity_key_field: string
  attributes: MasterModelAttribute[]
  matching_rules: { trim_whitespace?: boolean; normalize_case?: string; duplicate_action?: string }
  survivorship_rules: { default_strategy?: string; field_strategies?: Record<string, string> }
  quality_rules: { require_entity_key?: boolean; max_null_rate?: number }
  change_note: string
  spec_digest: string
  creator_name?: string
  publisher_name?: string
  published_at?: string | null
  created_at?: string
  updated_at?: string
}

export type MasterDataModel = {
  id: number
  workspace_id: number
  code: string
  name: string
  master_domain: string
  entity_key_field: string
  description: string
  status: 'ACTIVE' | 'DEPRECATED'
  owner_name?: string
  published_version_id?: number | null
  published_version?: number | null
  draft_version_id?: number | null
  draft_version?: number | null
  published_digest?: string | null
  published_attributes?: MasterModelAttribute[]
  attribute_count?: number
  usage_dataset_count?: number
  usage_job_count?: number
  updated_at?: string
}

export type GovernanceSkill = {
  id: number
  workspace_id: number
  workspace_name?: string
  workspace_code?: string
  is_owner_workspace?: boolean
  code: string
  name: string
  category: string
  applicable_mode: 'DERIVED_DATASET' | 'MASTER_DATA' | 'BOTH'
  visibility: 'WORKSPACE' | 'PLATFORM'
  version: number
  state: 'DRAFT' | 'PUBLISHED' | 'DEPRECATED'
  tags: string
  summary: string
  skill_md: string
  pipeline_template: Record<string, unknown>
  supported_modalities?: string[]
  etl_steps_template?: EtlStep[]
  recommended_provider: string
  usage_count: number
  source_job_id?: string | null
  creator_name?: string
  created_at?: string
  updated_at?: string
  recent_jobs?: { id: string; code: string; name: string; job_type: string; state: string; created_at: string }[]
}

export type AiQueryResponse = {
  dataset_id: number
  revision_id: number
  version: string
  total_matched: number
  returned: number
  columns: string[]
  rows: Record<string, unknown>[]
  groups: { group_key: string; row_count: number; value: unknown }[]
  execution_ms: number
}

export type DatasetProfileCol = {
  column: string
  inferred_type?: string
  non_null: number
  null_rate: number
  distinct_count_sampled: number
  sample_values: string[]
  top_values?: { value: string; count: number }[]
  min?: number
  max?: number
  mean?: number
}

export type DatasetProfile = {
  manifest_summary?: {
    files: number
    bytes: number
    rows: number
    missing_rows: number
    duplicate_rows: number
    samples: number
    profiled_rows: number
  }
  data_profile: DatasetProfileCol[]
  sample_rows: Record<string, unknown>[]
}

export type EtlOperatorDef = {
  op: string
  name: string
  category: string
  modalities: string[]
  description: string
  default_params: Record<string, unknown>
  param_schema: Record<string, string>
}

export type EtlStep = {
  id: string
  op: string
  title: string
  enabled: boolean
  params: Record<string, unknown>
}

export type EtlRecipeDef = {
  key: string
  name: string
  description: string
  job_type: 'DERIVED_DATASET' | 'MASTER_DATA'
  output_format: 'csv' | 'jsonl'
  modalities: string[]
  default_goal: string
  steps: EtlStep[]
}

export type EtlCatalog = {
  operators: EtlOperatorDef[]
  recipes: EtlRecipeDef[]
}

export type EtlIssue = {
  severity: 'high' | 'medium' | 'info'
  category: string
  title: string
  detail: string
  suggested_op: string
  suggested_params: Record<string, unknown>
}

export type QualityScoreCard = {
  completeness: number
  uniqueness: number
  standardization: number
  multimodal_validity: number
  overall_score: number
  record_count: number
}

export type EtlInspection = {
  modalities: string[]
  modality_counts: Record<string, number>
  total_files: number
  total_bytes: number
  total_records: number
  columns: { column: string; inferred_type: string; non_null: number; null_rate: number; sample_values: string[]; has_pii?: boolean }[]
  detected_pii_fields: string[]
  issues: EtlIssue[]
  source_summaries: { dataset_id: number; revision_id: number; slug: string; title: string; version: string; modalities: string[]; record_count: number }[]
  sample_records?: Record<string, unknown>[]
  before_quality?: QualityScoreCard
}

export type EtlPlanResult = {
  llm_used: boolean
  model: string
  latency_ms: number
  rationale: string
  recommended_output_format: 'csv' | 'jsonl'
  etl_steps: EtlStep[]
  fallback_reason?: string
  inspection?: EtlInspection
}

export type StepMetric = {
  step_id: string
  op: string
  title: string
  input_count: number
  output_count: number
  affected_count: number
  removed_count: number
  duration_ms: number
  status: string
  summary: string
}

export type EtlPreviewResult = {
  source_modalities: string[]
  input_count: number
  output_count: number
  curated_asset_count: number
  before_quality: QualityScoreCard
  after_quality: QualityScoreCard
  quality_delta: number
  step_metrics: StepMetric[]
  before_samples: Record<string, unknown>[]
  after_samples: Record<string, unknown>[]
  rejected_samples: { step: string; reason: string; record: Record<string, unknown> }[]
  quality_gate: {
    passed: boolean
    summary: string
    checks: { key: string; label: string; passed: boolean; detail: string }[]
    mdm_conformance?: { attribute: string; required: boolean; non_null: number; null_rate: number; status: string }[]
  }
  trace_steps: { step: string; status: string; detail: string; at?: string }[]
}

export type PageResponse<T> = {
  items: T[]
  total: number
  page: number
  page_size: number
  total_pages: number
  counts?: Record<string, number>
  facets?: { tags?: string[] }
}

export const modalityLabels: Record<string, string> = {
  tabular: '表格',
  text: '文本',
  image: '图像',
  audio: '音频',
  video: '视频',
  binary: '二进制',
  multimodal: '多模态',
}

export function modalityClass(m: string): string {
  const s = (m || '').trim().toLowerCase()
  if (s === 'tabular' || s === '表格') return 'mod-tabular'
  if (s === 'text' || s === '文本') return 'mod-text'
  if (s === 'image' || s === '图像') return 'mod-image'
  if (s === 'audio' || s === '音频') return 'mod-audio'
  if (s === 'video' || s === '视频') return 'mod-video'
  if (s === 'multimodal' || s === '多模态') return 'mod-multimodal'
  return 'mod-binary'
}

export const datasetKindLabels: Record<string, string> = {
  RAW: '原始数据',
  DERIVED: 'AI派生数据',
  MASTER_DATA: '主题主数据',
}

export type Asset = {
  entry_id: number
  id: string
  filename: string
  path: string
  modality: string
  kind: string
  subset: string
  split: string
  sample_id: string
  batch_code?: string | null
  sha256: string
  bytes: number
  row_count: number
  missing_rows: number
  duplicate_rows: number
  metadata?: Record<string, unknown>
}

export type Batch = {
  id: number
  code: string
  source_label: string
  new_generation: number
  file_count: number
  row_count: number
  sample_count: number
  total_bytes: number
  manifest_digest: string
  created_at: string
}

export type RevisionDetail = {
  card: Card
  versions: RevisionSummary[]
  files: Asset[]
  blockers: string[]
  batches: Batch[]
  lineage?: LineageInfo
}

export type DiffResult = {
  target_revision_id: number
  target_number: number
  target_state: string
  base_revision_id?: number | null
  added_count: number
  replaced_count: number
  removed_count: number
  blocker_count: number
  blockers: string[]
  added: Asset[]
  replaced: Asset[]
  removed: Asset[]
  spec_digest: string
  change_summary: string
  sample_count: number
  row_count: number
}

export type AuditEvent = {
  id: number
  actor: string
  client_type?: string
  slug?: string | null
  number?: number | null
  action: string
  resource_type?: string
  outcome?: string
  request_id?: string
  detail: string
  happened_at: string
}

export const roleLabels: Record<string, string> = {
  dict_admin: '字典管理员',
  editor: '数据编辑',
  reviewer: '审核员',
  reader: '数据读者',
  platform_admin: '平台超级管理员',
}

export const states: Record<string, string> = {
  DRAFT: '草稿',
  REVIEW: '待审核',
  PUBLISHED: '已发布',
  WITHDRAWN: '已撤回',
  ACTIVE: '正常',
  PENDING: '待激活',
  LOCKED: '已锁定',
  DISABLED: '已停用',
  QUEUED: '排队中',
  RUNNING: '执行中',
  SUCCEEDED: '已完成',
  FAILED: '失败',
  CANCELLED: '已取消',
}

export const taskStates: Record<string, string> = {
  PREFLIGHT: '预检中',
  PENDING_CONFIRM: '待确认',
  TRANSFERRING: '传输中',
  PAUSED: '已暂停',
  UPLOADED: '已传完',
  VERIFYING: '校验中',
  INGESTING: '登记中',
  INGESTED: '已入湖',
  FAILED: '失败',
  CONFLICT: '冲突',
  CANCELLED: '已取消',
  EXPIRED: '已过期',
}

export const actions: Record<string, string> = {
  create: '创建数据集',
  edit: '编辑卡片',
  edit_readme: '更新说明文档',
  ai_generate_readme: 'AI 自动生成说明',
  ai_query: 'AI探索查询',
  ai_etl_plan: 'AI 规划 ETL 流水线',
  ai_etl_preview: 'ETL 试运行预览',
  ai_governance_create: '创建AI治理任务',
  ai_governance_edit: '编辑AI治理任务',
  ai_governance_run: '执行AI治理任务',
  ai_governance_clone: '复制AI治理任务',
  ai_governance_cancel: '取消AI治理任务',
  ai_governance_delete: '删除AI治理任务',
  ai_governance_callback: 'AI治理外部回调',
  mdm_model_create: '创建主数据模型',
  mdm_model_save: '维护主数据模型草稿',
  mdm_model_publish: '发布主数据模型版本',
  mdm_model_fork: '派生主数据模型版本',
  skill_create: '创建治理SKILL',
  skill_update: '更新治理SKILL',
  skill_publish: '发布治理SKILL',
  skill_deprecate: '停用治理SKILL',
  skill_clone: '复制治理SKILL',
  skill_delete: '删除治理SKILL',
  skill_distill: '从任务沉淀SKILL',
  upload: '上传文件',
  unlink: '移除文件',
  submit: '提交审核',
  publish: '审核发布',
  reject: '退回修改',
  fork: '派生新版本',
  rollback_fork: '历史回退派生',
  withdraw: '撤回版本',
  archive: '归档',
  restore: '恢复',
  access: '读取原件',
  preview: '预览记录',
  client_verify: '客户端校验',
  batch_ingest: '批次入湖',
  transfer_create: '创建传输任务',
  transfer_cancel: '取消传输任务',
  spec_upgrade: '升级规范快照',
  dict_create: '创建字典',
  dict_fork: '派生字典草稿',
  dict_items_save: '维护字典项',
  dict_publish: '发布字典版本',
  field_create: '创建字段',
  schema_create: '创建模板',
  schema_publish: '发布模板',
  login_success: '登录成功',
  login_failed: '登录失败',
  login_locked: '触发登录锁定',
  logout: '退出登录',
  logout_all: '退出全部设备',
  user_create: '创建账号',
  user_update: '更新账号状态',
  user_unlock: '解锁账号',
  invite_activated: '激活邀请',
  password_reset_issued: '签发重置链接',
  password_reset: '重置密码',
  workspace_create: '创建工作区',
  member_roles_update: '变更成员角色',
  oauth_authorize: '客户端授权',
  oauth_token: '签发客户端凭据',
  oauth_revoke: '吊销客户端凭据',
  access_denied: '越权访问拒绝',
  self_review_blocked: '自审拦截',
}

export const size = (bytes: number) =>
  bytes < 1024
    ? bytes + ' B'
    : bytes < 1048576
      ? (bytes / 1024).toFixed(1) + ' KiB'
      : bytes < 1073741824
        ? (bytes / 1048576).toFixed(1) + ' MiB'
        : (bytes / 1073741824).toFixed(2) + ' GiB'

export const date = (value?: string | null) =>
  value
    ? new Date(value).toLocaleString('zh-CN', {
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
        hour12: false,
      })
    : '—'

let cachedCsrf = ''
export function setCsrfToken(token: string) {
  if (token) cachedCsrf = token
}
function getCsrfToken(): string {
  if (cachedCsrf) return cachedCsrf
  const m = document.cookie.match(/(?:^|;\s*)hdg_csrf=([^;]+)/)
  return m ? decodeURIComponent(m[1]) : ''
}

export class HttpError extends Error {
  status: number
  code: string
  requestId: string
  details: Record<string, unknown>
  constructor(status: number, code: string, message: string, requestId = '', details: Record<string, unknown> = {}) {
    super(message)
    this.status = status
    this.code = code
    this.requestId = requestId
    this.details = details
  }
}

export async function api<T = unknown>(
  path: string,
  method = 'GET',
  body?: unknown,
  opts?: { raw?: boolean; headers?: Record<string, string> },
): Promise<T> {
  const headers = new Headers(opts?.headers)
  if (!['GET', 'HEAD', 'OPTIONS'].includes(method.toUpperCase())) {
    const csrf = getCsrfToken()
    if (csrf) headers.set('X-CSRF-Token', csrf)
  }
  if (body !== undefined && !(body instanceof FormData)) {
    headers.set('Content-Type', 'application/json')
  }
  const res = await fetch('/api/v2' + path, {
    method,
    headers,
    credentials: 'include',
    body: body === undefined ? undefined : body instanceof FormData ? body : JSON.stringify(body),
  })
  if (!res.ok) {
    const payload = (await res.json().catch(() => null)) as Record<string, unknown> | null
    throw new HttpError(
      res.status,
      String(payload?.code || 'HTTP_ERROR'),
      String(payload?.message || '请求失败（' + res.status + '）'),
      String(payload?.request_id || ''),
      payload || {},
    )
  }
  if (opts?.raw) return (await res.blob()) as T
  const text = await res.text()
  return (text ? JSON.parse(text) : undefined) as T
}

export async function apiV3<T>(
  path: string,
  method = 'GET',
  body?: unknown,
  opts?: { headers?: Record<string, string> },
): Promise<T> {
  const headers = new Headers(opts?.headers)
  if (!['GET', 'HEAD', 'OPTIONS'].includes(method.toUpperCase())) {
    const csrf = getCsrfToken()
    if (csrf) headers.set('X-CSRF-Token', csrf)
  }
  if (body !== undefined && !(body instanceof FormData)) {
    headers.set('Content-Type', 'application/json')
  }
  const res = await fetch('/api/v3' + path, {
    method,
    headers,
    credentials: 'include',
    body: body === undefined ? undefined : body instanceof FormData ? body : JSON.stringify(body),
  })
  if (!res.ok) {
    const payload = (await res.json().catch(() => null)) as Record<string, unknown> | null
    throw new HttpError(
      res.status,
      String(payload?.code || 'HTTP_ERROR'),
      String(payload?.message || '请求失败（' + res.status + '）'),
      String(payload?.request_id || ''),
      payload || {},
    )
  }
  const text = await res.text()
  return (text ? JSON.parse(text) : undefined) as T
}

export async function apiRangeBytes(
  path: string,
  start: number,
  end: number,
): Promise<{ bytes: Uint8Array; total: number; status: number }> {
  const res = await fetch('/api/v2' + path, {
    method: 'GET',
    headers: { Range: `bytes=${start}-${end}` },
    credentials: 'include',
  })
  if (!res.ok) {
    const payload = (await res.json().catch(() => null)) as Record<string, unknown> | null
    throw new HttpError(
      res.status,
      String(payload?.code || 'HTTP_ERROR'),
      String(payload?.message || '请求失败（' + res.status + '）'),
      String(payload?.request_id || ''),
      payload || {},
    )
  }
  const cr = res.headers.get('Content-Range') || ''
  const m = cr.match(/bytes\s+\d+-\d+\/(\d+)/)
  const buf = new Uint8Array(await res.arrayBuffer())
  const total = m ? Number(m[1]) : buf.byteLength
  return { bytes: buf, total, status: res.status }
}
