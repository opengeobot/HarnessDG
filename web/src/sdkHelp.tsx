import { Workspace } from './api'
import { DataLakeDiagram } from './transfers'

export function SdkHelpPage({ workspace }: { workspace?: Workspace }) {
  const origin = window.location.origin
  const wsCode = workspace?.code || 'default'
  return (
    <div className="pageStack">
      <div className="pageHead">
        <div>
          <h1>客户端 SDK 与 AI 探索帮助</h1>
          <p>面向 AI for Science 的数据平台：使用 Python SDK / hdg 命令行完成上传入湖、版本拉取、AI 探索查询与治理任务编排。</p>
        </div>
      </div>

      <section className="card pad">
        <h2>1. 安装与环境自检（V3.0）</h2>
        <pre className="cmdBlock">{`python -m pip install ./harnessdg_sdk-3.0.0-py3-none-any.whl\n# 可选训练扩展（PyArrow / PyTorch IterableDataset）\npython -m pip install './harnessdg_sdk-3.0.0-py3-none-any.whl[train]'\nhdg doctor`}</pre>

        <h2 style={{ marginTop: 22 }}>2. 浏览器 PKCE 授权登录（无需手动复制密钥）</h2>
        <pre className="cmdBlock">{`hdg login --server ${origin} --workspace ${wsCode}\nhdg whoami\nhdg datasets list`}</pre>

        <h2 style={{ marginTop: 22 }}>3. AI 探索与结构化查询（供 LLM Agent / 科研脚本直接调用）</h2>
        <pre className="cmdBlock">{`hdg ai context --workspace ${wsCode} --json\nhdg ai search --workspace ${wsCode} --category "临床受试者" --json\nhdg ai profile <dataset-slug> --workspace ${wsCode} --json\nhdg ai query <dataset-slug> --filters '[{"field":"class_code","op":"eq","value":"WATER"}]' --limit 20 --json\nhdg ai lineage <dataset-slug> --workspace ${wsCode} --json\nhdg ai governance providers --workspace ${wsCode}`}</pre>

        <h2 style={{ marginTop: 22 }}>4. 本地预检与批量入湖</h2>
        <pre className="cmdBlock">{`hdg check ./east_batch --mode append\nhdg push ./east_batch --dataset <dataset-slug> --workspace ${wsCode} --strategy auto`}</pre>

        <h2 style={{ marginTop: 22 }}>5. 按版本拉取与离线校验</h2>
        <pre className="cmdBlock">{`hdg pull <dataset-slug> --workspace ${wsCode} --version v1 --out ./local/v1 --resume\nhdg verify ./local/v1`}</pre>

        <h2 style={{ marginTop: 22 }}>6. V3 分支 / MR / 检索 / MCP 桥接</h2>
        <pre className="cmdBlock">{`hdg branch list <dataset-slug> --workspace ${wsCode}\nhdg mr list <dataset-slug> --workspace ${wsCode}\nhdg search "胃电图" --workspace ${wsCode} --json\nhdg mcp --server ${origin} --token hdg_pat_xxx`}</pre>
      </section>

      <section className="card pad">
        <h2 style={{ marginBottom: 14 }}>数据湖四层架构</h2>
        <DataLakeDiagram />
      </section>
    </div>
  )
}
