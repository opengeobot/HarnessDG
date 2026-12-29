import { Workspace } from './api'
import { DataLakeDiagram } from './transfers'

export function SdkHelpPage({ workspace }: { workspace?: Workspace }) {
  const origin = window.location.origin
  const wsCode = workspace?.code || 'default'
  return (
    <div className="pageStack">
      <div className="pageHead">
        <div>
          <h1>客户端 SDK 与帮助</h1>
          <p>在个人电脑上使用 Python SDK 与 hdg 命令行完成目录预检、小文件打包、大文件分块续传与固定版本拉取。</p>
        </div>
      </div>

      <section className="card pad">
        <h2>1. 安装与环境自检</h2>
        <pre className="cmdBlock">{`python -m pip install ./harnessdg_sdk-2.0.0-py3-none-any.whl\nhdg doctor`}</pre>

        <h2 style={{ marginTop: 22 }}>2. 浏览器 PKCE 授权登录（无需手动复制密钥）</h2>
        <pre className="cmdBlock">{`hdg login --server ${origin} --workspace ${wsCode}\nhdg whoami\nhdg datasets list`}</pre>

        <h2 style={{ marginTop: 22 }}>3. 本地预检与批量入湖</h2>
        <pre className="cmdBlock">{`hdg check ./east_batch --mode append\nhdg push ./east_batch --dataset survey/land-cover --workspace ${wsCode} --strategy auto`}</pre>

        <h2 style={{ marginTop: 22 }}>4. 按版本拉取与离线校验</h2>
        <pre className="cmdBlock">{`hdg pull survey/land-cover --workspace ${wsCode} --version v1 --out ./local/v1 --resume\nhdg verify ./local/v1`}</pre>
      </section>

      <section className="card pad">
        <h2 style={{ marginBottom: 14 }}>数据湖四层架构</h2>
        <DataLakeDiagram />
      </section>
    </div>
  )
}
