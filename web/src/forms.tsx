import { useState, FormEvent } from 'react'
import { FileUp } from 'lucide-react'
import { api, Card, empty, Metadata } from './api'
import { icons, Modal } from './shared'

type FormProps = { close: () => void; finish: (dataset: number) => void; card?: Card }
export function CardForm({ card, close, finish }: FormProps) {
  const [data, setData] = useState<Metadata>(card || empty)
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  const field = (name: keyof Metadata) => ({
    value: data[name],
    onChange: (e: { target: { value: string } }) => setData({ ...data, [name]: e.target.value }),
  })
  async function save(e: FormEvent) {
    e.preventDefault()
    setError('')
    setBusy(true)
    try {
      const input = Object.fromEntries(Object.keys(empty).map((k) => [k, data[k as keyof Metadata]]))
      if (card) {
        await api('/versions/' + card.id, 'PUT', input)
        finish(card.dataset_id)
      } else {
        const result = await api<{ id: number }>('/datasets', 'POST', input)
        finish(result.id)
      }
    } catch (e) {
      setError((e as Error).message)
      setBusy(false)
    }
  }
  return (
    <Modal title={card ? '编辑数据集卡片' : '新建数据集'} close={close}>
      <form onSubmit={save}>
        <div className="pair">
          <label>
            数据集名称 *<input required {...field('title')} maxLength={100} placeholder="例如 地表覆盖样本" />
          </label>
          <label>
            唯一标识 *
            <input
              required
              disabled={!!card}
              {...field('slug')}
              placeholder="team/land-cover"
              maxLength={96}
            />
          </label>
        </div>
        <small>标识由命名空间和名称组成，支持小写字母、数字、短横线和下划线。创建后固定。</small>
        <div className="pair">
          <label>
            主要模态
            <select {...field('modality')}>
              {Object.keys(icons).map((k) => (
                <option key={k}>{k}</option>
              ))}
            </select>
          </label>
          <label>
            任务
            <input {...field('task')} maxLength={80} placeholder="例如 图像分类" />
          </label>
        </div>
        <label>
          简介及用途
          <textarea
            {...field('summary')}
            maxLength={2000}
            placeholder="描述数据结构、采集范围、使用场景和限制"
            rows={3}
          />
        </label>
        <label>
          数据来源
          <input {...field('source')} maxLength={500} placeholder="采集批次、来源系统或上游版本" />
        </label>
        <div className="pair">
          <label>
            授权条件
            <input {...field('license')} maxLength={200} placeholder="适用协议或内部授权范围" />
          </label>
          <label>
            标签
            <input {...field('tags')} maxLength={200} placeholder="用逗号分隔" />
          </label>
        </div>
        <small>* 为创建必填项。提审前请补全任务、简介、来源和授权条件。</small>
        {error && <p className="error">{error}</p>}
        <footer>
          <button type="button" onClick={close}>
            取消
          </button>
          <button className="primary" disabled={busy}>
            {card ? '保存修改' : '创建草稿'}
          </button>
        </footer>
      </form>
    </Modal>
  )
}

export function Upload({ card, close, finish }: Required<FormProps>) {
  const [error, setError] = useState('')
  const [busy, setBusy] = useState(false)
  async function save(e: FormEvent<HTMLFormElement>) {
    e.preventDefault()
    setError('')
    setBusy(true)
    try {
      await api('/versions/' + card.id + '/files', 'POST', new FormData(e.currentTarget))
      finish(card.dataset_id)
    } catch (e) {
      setError((e as Error).message)
      setBusy(false)
    }
  }
  return (
    <Modal title={'上传到 v' + card.number + ' 草稿'} close={close}>
      <form onSubmit={save}>
        <label className="drop">
          <FileUp size={28} />
          选择一个本地文件
          <input type="file" name="file" required />
        </label>
        <small>
          单文件最多 64 MiB。CSV、JSON 数组、JSONL 文件将解析入库，须为 UTF-8，最多 12 MiB 和 5
          万行。其他文件保留原件。
        </small>
        <div className="pair">
          <label>
            子集
            <input name="subset" defaultValue="default" maxLength={64} required />
          </label>
          <label>
            分片
            <select name="split">
              <option value="train">训练 · train</option>
              <option value="validation">验证 · validation</option>
              <option value="test">测试 · test</option>
              <option value="other">其他 · other</option>
            </select>
          </label>
        </div>
        {error && <p className="error">{error}</p>}
        <footer>
          <button type="button" onClick={close}>
            取消
          </button>
          <button className="primary" disabled={busy}>
            {busy ? '正在导入…' : '上传并检查'}
          </button>
        </footer>
      </form>
    </Modal>
  )
}
