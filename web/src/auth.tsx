import { FormEvent, useState } from 'react'
import { Eye, EyeOff, Layers3, ShieldCheck } from 'lucide-react'
import { api, MeResponse, setCsrfToken, Workspace } from './api'
import { Modal } from './shared'

export function BrandLogo({ dark = false }: { dark?: boolean }) {
  return (
    <div className={'brand ' + (dark ? 'dark' : '')}>
      <span className="brandIcon">
        <Layers3 size={18} />
      </span>
      <span>Harness</span>
      <span className="brandAccent">DG</span>
    </div>
  )
}

export function LoginPage({ onSuccess }: { onSuccess: (me: MeResponse) => void }) {
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [showPwd, setShowPwd] = useState(false)
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const [helpOpen, setHelpOpen] = useState(false)

  async function submit(e: FormEvent) {
    e.preventDefault()
    setError('')
    setBusy(true)
    try {
      const res = await api<MeResponse>('/auth/login', 'POST', { username, password })
      setCsrfToken(res.csrf_token)
      onSuccess(res)
    } catch (err) {
      setError((err as Error).message)
      setBusy(false)
    }
  }

  return (
    <main className="loginShell">
      <section className="loginHero">
        <BrandLogo dark />
        <div className="heroBody">
          <h1>数据集管理与治理</h1>
          <p>使用个人账号进入工作区。</p>
          <p>在网页管理数据，在本地按版本取用。</p>
        </div>
        <div className="heroFoot">DATASET WORKSPACE</div>
      </section>
      <section className="loginFormSide">
        <form onSubmit={submit} className="loginForm">
          <h1>账号登录</h1>
          <label>
            用户名
            <input
              type="text"
              autoComplete="username"
              placeholder="请输入用户名"
              required
              value={username}
              onChange={(e) => setUsername(e.target.value)}
            />
          </label>
          <label>
            <div className="labelRow">
              <span>密码</span>
              <button type="button" className="textLink" onClick={() => setHelpOpen(true)}>
                忘记密码?
              </button>
            </div>
            <div className="pwdWrap">
              <input
                type={showPwd ? 'text' : 'password'}
                autoComplete="current-password"
                placeholder="请输入密码"
                required
                value={password}
                onChange={(e) => setPassword(e.target.value)}
              />
              <button
                type="button"
                className="pwdToggle"
                aria-label={showPwd ? '隐藏密码' : '显示密码'}
                onClick={() => setShowPwd(!showPwd)}
              >
                {showPwd ? <EyeOff size={16} /> : <Eye size={16} />}
                {showPwd ? '隐藏' : '显示'}
              </button>
            </div>
          </label>
          {error && <p className="error">{error}</p>}
          <button className="primary full" disabled={busy}>
            {busy ? '登录中…' : '登录'}
          </button>
          <small className="loginHint">还没有账号？请联系管理员开通。</small>
        </form>
      </section>
      {helpOpen && (
        <Modal title="找回密码与账号开通" close={() => setHelpOpen(false)}>
          <p>
            本平台采用个人账号管理。忘记密码或需要开通新账号时，请联系本组织平台管理员核验身份。
          </p>
          <p>
            管理员会在「系统管理 → 用户与角色」签发一次性链接（邀请链接默认 24 小时有效，重置链接默认 30
            分钟有效）。完成重置后，原有网页会话与客户端授权将自动失效。
          </p>
          <footer>
            <button className="primary" onClick={() => setHelpOpen(false)}>
              知道了
            </button>
          </footer>
        </Modal>
      )}
    </main>
  )
}

export function TokenPasswordPage({
  mode,
  token,
  onDone,
}: {
  mode: 'activate' | 'reset'
  token: string
  onDone: () => void
}) {
  const [password, setPassword] = useState('')
  const [confirmPwd, setConfirmPwd] = useState('')
  const [error, setError] = useState('')
  const [ok, setOk] = useState(false)
  const [busy, setBusy] = useState(false)

  async function submit(e: FormEvent) {
    e.preventDefault()
    setError('')
    if (password.length < 8) {
      setError('密码长度至少 8 位')
      return
    }
    if (password !== confirmPwd) {
      setError('两次输入的密码不一致')
      return
    }
    setBusy(true)
    try {
      await api(mode === 'activate' ? '/auth/activate' : '/auth/reset-password', 'POST', {
        token,
        password,
      })
      setOk(true)
    } catch (err) {
      setError((err as Error).message)
      setBusy(false)
    }
  }

  return (
    <main className="centerShell">
      <div className="card centerCard">
        <BrandLogo />
        <h1>{mode === 'activate' ? '激活个人账号' : '重置登录密码'}</h1>
        {ok ? (
          <>
            <p className="good">
              <ShieldCheck size={18} /> 密码已设置成功，旧会话已全部失效。
            </p>
            <button className="primary full" onClick={onDone}>
              前往登录
            </button>
          </>
        ) : (
          <form onSubmit={submit}>
            <label>
              新密码（至少 8 位）
              <input
                type="password"
                required
                minLength={8}
                value={password}
                onChange={(e) => setPassword(e.target.value)}
              />
            </label>
            <label>
              确认新密码
              <input
                type="password"
                required
                minLength={8}
                value={confirmPwd}
                onChange={(e) => setConfirmPwd(e.target.value)}
              />
            </label>
            {error && <p className="error">{error}</p>}
            <button className="primary full" disabled={busy}>
              {busy ? '提交中…' : '确认并生效'}
            </button>
          </form>
        )}
      </div>
    </main>
  )
}

export function OAuthConsentPage({
  workspaces,
  params,
  onCancel,
}: {
  workspaces: Workspace[]
  params: URLSearchParams
  onCancel: () => void
}) {
  const targetCode = params.get('workspace') || ''
  const matchedWs = workspaces.find((w) => w.code === targetCode || String(w.id) === targetCode) || workspaces[0]
  const [wsId, setWsId] = useState<number>(matchedWs?.id || 0)
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)

  async function approve() {
    setError('')
    setBusy(true)
    try {
      const res = await api<{ code: string; redirect_uri: string; state: string }>('/oauth/authorize', 'POST', {
        workspace_id: wsId,
        client_id: 'hdg-cli',
        redirect_uri: params.get('redirect_uri') || '',
        code_challenge: params.get('code_challenge') || '',
        code_challenge_method: params.get('code_challenge_method') || 'S256',
        state: params.get('state') || '',
      })
      const sep = res.redirect_uri.includes('?') ? '&' : '?'
      window.location.href = `${res.redirect_uri}${sep}code=${encodeURIComponent(res.code)}${res.state ? `&state=${encodeURIComponent(res.state)}` : ''}`
    } catch (err) {
      setError((err as Error).message)
      setBusy(false)
    }
  }

  return (
    <main className="centerShell">
      <div className="card centerCard">
        <BrandLogo />
        <h1>授权本地客户端 (hdg CLI)</h1>
        <p>确认后，命令行工具将获得您本人账号在所选工作区内的短期访问权限（可随时在网页退出或吊销）。</p>
        <label>
          授权工作区
          <select value={wsId} onChange={(e) => setWsId(Number(e.target.value))}>
            {workspaces.map((w) => (
              <option key={w.id} value={w.id}>
                {w.name} ({w.code})
              </option>
            ))}
          </select>
        </label>
        {error && <p className="error">{error}</p>}
        <div className="btnRow">
          <button onClick={onCancel}>取消</button>
          <button className="primary" disabled={busy || !wsId} onClick={approve}>
            {busy ? '授权中…' : '确认授权'}
          </button>
        </div>
      </div>
    </main>
  )
}
