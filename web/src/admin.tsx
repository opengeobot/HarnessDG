import { FormEvent, useEffect, useState } from 'react'
import { Plus } from 'lucide-react'
import { api, PageResponse, roleLabels, Workspace, WorkspaceRole } from './api'
import { Modal, Pagination, StateBadge } from './shared'

type AdminUser = {
  id: number
  username: string
  display_name: string
  status: string
  is_platform_admin: boolean
  is_legacy: boolean
  memberships: { workspace_id: number; workspace_code: string; workspace_name: string; role: WorkspaceRole }[]
}

const ALL_ROLES: WorkspaceRole[] = ['dict_admin', 'editor', 'reviewer', 'reader']

export function AdminPage({
  workspaces,
  onWorkspacesChange,
}: {
  workspaces: Workspace[]
  onWorkspacesChange: () => void
}) {
  const [users, setUsers] = useState<AdminUser[]>([])
  const [total, setTotal] = useState(0)
  const [page, setPage] = useState(1)
  const [pageSize, setPageSize] = useState(10)
  const [q, setQ] = useState('')
  const [debouncedQ, setDebouncedQ] = useState('')
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [createUserOpen, setCreateUserOpen] = useState(false)
  const [createWsOpen, setCreateWsOpen] = useState(false)
  const [roleTarget, setRoleTarget] = useState<AdminUser>()
  const [roleWsId, setRoleWsId] = useState<number>(workspaces[0]?.id || 0)
  const [selectedRoles, setSelectedRoles] = useState<WorkspaceRole[]>([])
  const [roleIsAdmin, setRoleIsAdmin] = useState(false)
  const [oneTimeLink, setOneTimeLink] = useState<{ title: string; url: string }>()

  useEffect(() => {
    const t = setTimeout(() => {
      setDebouncedQ(q.trim())
      setPage(1)
    }, 200)
    return () => clearTimeout(t)
  }, [q])

  async function loadUsers(overridePage?: number, overrideSize?: number) {
    setError('')
    try {
      const p = overridePage ?? page
      const s = overrideSize ?? pageSize
      const res = await api<PageResponse<AdminUser>>(
        `/users?q=${encodeURIComponent(debouncedQ)}&page=${p}&page_size=${s}`,
      )
      setUsers(res.items)
      setTotal(res.total)
      if (res.page !== p) setPage(res.page)
    } catch (e) {
      setError((e as Error).message)
    }
  }

  useEffect(() => {
    loadUsers()
  }, [debouncedQ, page, pageSize])

  function openRoles(u: AdminUser, wsId?: number) {
    const wid = wsId || workspaces[0]?.id || 0
    setRoleTarget(u)
    setRoleWsId(wid)
    setRoleIsAdmin(u.is_platform_admin)
    setSelectedRoles(u.memberships.filter((m) => m.workspace_id === wid).map((m) => m.role))
  }

  return (
    <div className="pageStack">
      <div className="pageHead">
        <div>
          <h1>系统管理 · 用户与角色</h1>
          <p>管理个人账号生命周期、工作区及 RBAC 授权。平台超级管理员默认具备平台全部工作区与业务操作权限。</p>
        </div>
        <div className="btnRow">
          <button onClick={() => setCreateWsOpen(true)}>
            <Plus size={15} /> 新建工作区
          </button>
          <button className="primary" onClick={() => setCreateUserOpen(true)}>
            <Plus size={15} /> 开通账号
          </button>
        </div>
      </div>

      <div className="toolbar">
        <input
          type="search"
          aria-label="搜索账号"
          placeholder="搜索用户名或显示名"
          value={q}
          onChange={(e) => setQ(e.target.value)}
        />
      </div>

      {error && <p className="error">{error}</p>}
      {notice && <p className="callout">{notice}</p>}

      <section className="card">
        <div className="scroll">
          <table>
            <thead>
              <tr>
                <th>账号 / 显示名</th>
                <th>状态</th>
                <th>超级管理员</th>
                <th>工作区角色</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {users.map((u) => (
                <tr key={u.id}>
                  <td>
                    <b>{u.display_name}</b>
                    <small>
                      <code>{u.username}</code>
                    </small>
                  </td>
                  <td>
                    <StateBadge state={u.status} />
                  </td>
                  <td>{u.is_platform_admin ? <span className="pill mint">超级管理员</span> : '—'}</td>
                  <td className="wrap">
                    {u.is_platform_admin ? (
                      <span className="pill mint" style={{ marginRight: 4, marginBottom: 4 }}>
                        平台全部权限
                      </span>
                    ) : u.memberships.length ? (
                      u.memberships.map((m) => (
                        <span key={`${m.workspace_id}-${m.role}`} className="pill neutral" style={{ marginRight: 4, marginBottom: 4 }}>
                          {m.workspace_code}: {roleLabels[m.role]}
                        </span>
                      ))
                    ) : (
                      '无业务角色'
                    )}
                  </td>
                  <td className="nowrap">
                    {!u.is_legacy && (
                      <div className="btnRow">
                        <button className="compactBtn" onClick={() => openRoles(u)}>
                          分配角色
                        </button>
                        {u.status === 'LOCKED' && (
                          <button
                            className="compactBtn"
                            onClick={async () => {
                              await api(`/users/${u.id}/unlock`, 'POST')
                              setNotice(`已解锁账号 ${u.username}`)
                              loadUsers()
                            }}
                          >
                            解锁
                          </button>
                        )}
                        {u.status !== 'DISABLED' && (
                          <button
                            className="compactBtn"
                            onClick={async () => {
                              const res = await api<{ reset_url: string }>(`/users/${u.id}/reset-link`, 'POST')
                              setOneTimeLink({
                                title: `密码重置链接 · ${u.username}（30 分钟有效）`,
                                url: `${window.location.origin}${res.reset_url}`,
                              })
                            }}
                          >
                            重置链接
                          </button>
                        )}
                        <button
                          className="compactBtn"
                          onClick={async () => {
                            const next = u.status === 'DISABLED' ? 'ACTIVE' : 'DISABLED'
                            try {
                              await api(`/users/${u.id}`, 'PATCH', { status: next })
                              setNotice(`${u.username} 状态已更新为 ${next}`)
                              loadUsers()
                            } catch (e) {
                              setError((e as Error).message)
                            }
                          }}
                        >
                          {u.status === 'DISABLED' ? '恢复' : '停用'}
                        </button>
                      </div>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        {users.length ? (
          <Pagination
            page={page}
            pageSize={pageSize}
            total={total}
            unit="个账号"
            onChange={(nextPage, nextSize) => {
              setPage(nextSize !== pageSize ? 1 : nextPage)
              setPageSize(nextSize)
            }}
          />
        ) : (
          <div className="blank">暂无匹配账号</div>
        )}
      </section>

      {createUserOpen && (
        <CreateUserModal
          workspaces={workspaces}
          close={() => setCreateUserOpen(false)}
          created={(username, inviteUrl) => {
            setCreateUserOpen(false)
            setOneTimeLink({
              title: `一次性邀请激活链接 · ${username}（24 小时有效）`,
              url: `${window.location.origin}${inviteUrl}`,
            })
            loadUsers()
          }}
        />
      )}

      {createWsOpen && (
        <CreateWorkspaceModal
          close={() => setCreateWsOpen(false)}
          created={() => {
            setCreateWsOpen(false)
            onWorkspacesChange()
          }}
        />
      )}

      {roleTarget && (
        <Modal title={`分配角色 · ${roleTarget.display_name}`} close={() => setRoleTarget(undefined)}>
          <label>
            目标工作区
            <select
              value={roleWsId}
              onChange={(e) => {
                const wid = Number(e.target.value)
                setRoleWsId(wid)
                setSelectedRoles(roleTarget.memberships.filter((m) => m.workspace_id === wid).map((m) => m.role))
              }}
            >
              {workspaces.map((w) => (
                <option key={w.id} value={w.id}>
                  {w.name} ({w.code})
                </option>
              ))}
            </select>
          </label>
          <div className="fieldChecklist">
            <label className="checkLine">
              <input
                type="checkbox"
                checked={roleIsAdmin}
                onChange={(e) => setRoleIsAdmin(e.target.checked)}
              />
              平台超级管理员（拥有平台全部工作区与业务权限）
            </label>
            {ALL_ROLES.map((r) => (
              <label key={r} className="checkLine">
                <input
                  type="checkbox"
                  checked={selectedRoles.includes(r)}
                  onChange={(e) =>
                    setSelectedRoles(e.target.checked ? [...selectedRoles, r] : selectedRoles.filter((x) => x !== r))
                  }
                />
                {roleLabels[r]} (<code>{r}</code>)
              </label>
            ))}
          </div>
          <footer>
            <button onClick={() => setRoleTarget(undefined)}>取消</button>
            <button
              className="primary"
              onClick={async () => {
                try {
                  if (roleIsAdmin !== roleTarget.is_platform_admin) {
                    await api(`/users/${roleTarget.id}`, 'PATCH', { is_platform_admin: roleIsAdmin })
                  }
                  await api(`/workspaces/${roleWsId}/members/${roleTarget.id}`, 'PUT', { roles: selectedRoles })
                  setRoleTarget(undefined)
                  setNotice('成员角色已更新并立即生效')
                  loadUsers()
                  onWorkspacesChange()
                } catch (e) {
                  setError((e as Error).message)
                  setRoleTarget(undefined)
                }
              }}
            >
              保存授权
            </button>
          </footer>
        </Modal>
      )}

      {oneTimeLink && (
        <Modal title={oneTimeLink.title} close={() => setOneTimeLink(undefined)}>
          <p>请通过安全渠道私下发送给本人。该链接仅显示一次且只能使用一次。</p>
          <pre className="cmdBlock">{oneTimeLink.url}</pre>
          <footer>
            <button className="primary" onClick={() => setOneTimeLink(undefined)}>
              我已保存
            </button>
          </footer>
        </Modal>
      )}
    </div>
  )
}

function CreateUserModal({
  workspaces,
  close,
  created,
}: {
  workspaces: Workspace[]
  close: () => void
  created: (username: string, inviteUrl: string) => void
}) {
  const [username, setUsername] = useState('')
  const [displayName, setDisplayName] = useState('')
  const [wsId, setWsId] = useState<number>(workspaces[0]?.id || 0)
  const [roles, setRoles] = useState<WorkspaceRole[]>(['reader'])
  const [isPlatformAdmin, setIsPlatformAdmin] = useState(false)
  const [error, setError] = useState('')

  async function submit(e: FormEvent) {
    e.preventDefault()
    setError('')
    try {
      const res = await api<{ invite_url: string }>('/users', 'POST', {
        username,
        display_name: displayName,
        is_platform_admin: isPlatformAdmin,
        workspace_id: wsId || null,
        roles,
      })
      created(username, res.invite_url)
    } catch (err) {
      setError((err as Error).message)
    }
  }

  return (
    <Modal title="开通个人账号" close={close}>
      <form onSubmit={submit}>
        <div className="pair">
          <label>
            用户名 *
            <input required value={username} onChange={(e) => setUsername(e.target.value)} placeholder="linchen" />
          </label>
          <label>
            显示名称 *
            <input required value={displayName} onChange={(e) => setDisplayName(e.target.value)} placeholder="林辰" />
          </label>
        </div>
        <label>
          初始工作区
          <select value={wsId} onChange={(e) => setWsId(Number(e.target.value))}>
            {workspaces.map((w) => (
              <option key={w.id} value={w.id}>
                {w.name} ({w.code})
              </option>
            ))}
          </select>
        </label>
        <div className="fieldChecklist">
          <label className="checkLine">
            <input
              type="checkbox"
              checked={isPlatformAdmin}
              onChange={(e) => setIsPlatformAdmin(e.target.checked)}
            />
            设为平台超级管理员（拥有平台全部工作区与业务权限）
          </label>
          {ALL_ROLES.map((r) => (
            <label key={r} className="checkLine">
              <input
                type="checkbox"
                checked={roles.includes(r)}
                onChange={(e) => setRoles(e.target.checked ? [...roles, r] : roles.filter((x) => x !== r))}
              />
              {roleLabels[r]}
            </label>
          ))}
        </div>
        {error && <p className="error">{error}</p>}
        <footer>
          <button type="button" onClick={close}>取消</button>
          <button className="primary">创建并生成邀请链接</button>
        </footer>
      </form>
    </Modal>
  )
}

function CreateWorkspaceModal({ close, created }: { close: () => void; created: () => void }) {
  const [code, setCode] = useState('')
  const [name, setName] = useState('')
  const [desc, setDesc] = useState('')
  const [error, setError] = useState('')

  async function submit(e: FormEvent) {
    e.preventDefault()
    setError('')
    try {
      await api('/workspaces', 'POST', { code, name, description: desc })
      created()
    } catch (err) {
      setError((err as Error).message)
    }
  }

  return (
    <Modal title="新建工作区" close={close}>
      <form onSubmit={submit}>
        <div className="pair">
          <label>
            工作区名称 *
            <input required value={name} onChange={(e) => setName(e.target.value)} placeholder="城市调查组" />
          </label>
          <label>
            编码 *
            <input required value={code} onChange={(e) => setCode(e.target.value)} placeholder="city" />
          </label>
        </div>
        <label>
          说明
          <input value={desc} onChange={(e) => setDesc(e.target.value)} />
        </label>
        {error && <p className="error">{error}</p>}
        <footer>
          <button type="button" onClick={close}>取消</button>
          <button className="primary">创建工作区</button>
        </footer>
      </form>
    </Modal>
  )
}
