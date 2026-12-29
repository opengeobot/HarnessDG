import { useRef, useState } from 'react'
import { FolderUp, UploadCloud, X } from 'lucide-react'
import { api, size } from './api'

interface ChunkUploaderProps {
  workspaceId: number
  datasetId: number
  revisionId: number
  generation: number
  subset: string
  split: string
  onDone: () => void
  onError: (msg: string) => void
}

async function sha256Hex(buf: ArrayBuffer): Promise<string> {
  const hash = await crypto.subtle.digest('SHA-256', buf)
  return Array.from(new Uint8Array(hash))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('')
}

function guessModality(name: string): string {
  const ext = name.split('.').pop()?.toLowerCase() || ''
  if (['csv', 'json', 'jsonl', 'parquet'].includes(ext)) return 'tabular'
  if (['jpg', 'jpeg', 'png', 'webp', 'gif', 'tif', 'tiff'].includes(ext)) return 'image'
  if (['wav', 'mp3', 'ogg', 'flac'].includes(ext)) return 'audio'
  if (['mp4', 'webm'].includes(ext)) return 'video'
  if (['txt', 'md', 'pdf'].includes(ext)) return 'text'
  return 'binary'
}

export function ChunkUploader({
  workspaceId,
  datasetId,
  revisionId,
  generation,
  subset,
  split,
  onDone,
  onError,
}: ChunkUploaderProps) {
  const [busy, setBusy] = useState(false)
  const [status, setStatus] = useState('')
  const [pct, setPct] = useState(0)
  const [dragging, setDragging] = useState(false)
  const cancelRef = useRef(false)
  const dirInputRef = useRef<HTMLInputElement>(null)
  const fileInputRef = useRef<HTMLInputElement>(null)

  async function uploadFiles(fileList: File[]) {
    if (!fileList.length || busy) return
    cancelRef.current = false
    setBusy(true)
    setPct(0)
    try {
      const partSize = 8 * 1024 * 1024
      const totalBytes = fileList.reduce((s, f) => s + f.size, 0)
      if (totalBytes === 0) throw new Error('所选文件均为空文件')

      setStatus(`正在计算 ${fileList.length} 个文件 SHA-256（${size(totalBytes)}）...`)
      const objects: Array<Record<string, unknown>> = []
      const entries: Array<Record<string, unknown>> = []
      for (let i = 0; i < fileList.length; i++) {
        if (cancelRef.current) throw new Error('已取消上传')
        const f = fileList[i]
        const relPath = ((f as File & { webkitRelativePath?: string }).webkitRelativePath || f.name).replace(/\\/g, '/')
        if (f.size <= 0) continue
        const fullBuf = await f.arrayBuffer()
        const sha = await sha256Hex(fullBuf)
        objects.push({
          object_index: i + 1,
          kind: 'FILE',
          display_name: f.name,
          total_bytes: f.size,
          sha256: sha,
          part_size: Math.min(partSize, Math.max(f.size, 1)),
        })
        entries.push({
          path: relPath,
          bytes: f.size,
          sha256: sha,
          modality: guessModality(f.name),
          subset: subset || 'default',
          split: split || 'other',
          sample_id: '',
          operation: 'add',
          object_index: i + 1,
          member_index: 0,
        })
      }

      const idem = `web-chunk-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
      const taskResp = await api<{ task: { id: string } }>(
        `/workspaces/${workspaceId}/datasets/${datasetId}/revisions/${revisionId}/transfers`,
        'POST',
        {
          expected_generation: generation,
          mode: 'append',
          strategy: 'direct',
          manifest_digest: '',
          note: `Web 分片上传 ${entries.length} 个文件`,
        },
        { headers: { 'Idempotency-Key': idem } },
      )
      const tid = taskResp.task.id

      await api(`/workspaces/${workspaceId}/transfers/${tid}/manifest/1`, 'PUT', { objects, entries })
      const pre = await api<{ state: string; conflicts: number; objects: Array<{ id: string; object_index: number; part_size: number; part_count: number }> }>(
        `/workspaces/${workspaceId}/transfers/${tid}/preflight`,
        'POST',
      )
      if (pre.state === 'CONFLICT') {
        throw new Error(`服务端预检发现 ${pre.conflicts} 处冲突，请检查路径或摘要`)
      }

      let uploadedBytes = 0
      const csrf = document.cookie
        .split(';')
        .map((c) => c.trim())
        .find((c) => c.startsWith('hdg_csrf='))
        ?.split('=')[1] || ''

      for (const so of pre.objects) {
        if (cancelRef.current) {
          await api(`/workspaces/${workspaceId}/transfers/${tid}/cancel`, 'POST').catch(() => {})
          throw new Error('已取消上传')
        }
        const file = fileList[so.object_index - 1]
        const ps = so.part_size
        const parts: Array<{ pnum: number; offset: number; length: number }> = []
        for (let pnum = 1; pnum <= so.part_count; pnum++) {
          const offset = (pnum - 1) * ps
          const length = Math.min(ps, file.size - offset)
          parts.push({ pnum, offset, length })
        }

        // 3-way concurrent chunk upload (server lock-free part streaming)
        let cursor = 0
        async function worker() {
          while (cursor < parts.length) {
            if (cancelRef.current) return
            const item = parts[cursor++]
            const chunkBuf = await file.slice(item.offset, item.offset + item.length).arrayBuffer()
            const csha = await sha256Hex(chunkBuf)
            const res = await fetch(
              `/api/v2/workspaces/${workspaceId}/transfers/${tid}/objects/${so.id}/parts/${item.pnum}`,
              {
                method: 'PUT',
                credentials: 'include',
                headers: {
                  'Content-Type': 'application/octet-stream',
                  'X-CSRF-Token': decodeURIComponent(csrf),
                  'X-Part-Offset': String(item.offset),
                  'X-Part-Length': String(item.length),
                  'X-Part-Sha256': csha,
                },
                body: chunkBuf,
              },
            )
            if (!res.ok) {
              const err = (await res.json().catch(() => null)) as { message?: string } | null
              throw new Error(err?.message || `分块 #${item.pnum} 上传失败 (${res.status})`)
            }
            uploadedBytes += item.length
            const nextPct = Math.min(99, Math.round((uploadedBytes * 100) / totalBytes))
            setPct(nextPct)
            setStatus(`分片上传中 ${size(uploadedBytes)} / ${size(totalBytes)} (${nextPct}%)`)
          }
        }
        await Promise.all(Array.from({ length: Math.min(3, parts.length) }, () => worker()))
        if (cancelRef.current) {
          await api(`/workspaces/${workspaceId}/transfers/${tid}/cancel`, 'POST').catch(() => {})
          throw new Error('已取消上传')
        }
        await api(`/workspaces/${workspaceId}/transfers/${tid}/objects/${so.id}/complete`, 'POST')
      }

      setStatus('正在提交异步校验与入湖...')
      await api(`/workspaces/${workspaceId}/transfers/${tid}/complete`, 'POST')
      for (let t = 0; t < 180; t++) {
        await new Promise((r) => setTimeout(r, 800))
        const det = await api<{ task: { state: string; error_message?: string } }>(
          `/workspaces/${workspaceId}/transfers/${tid}`,
        )
        const st = det.task.state
        if (st === 'INGESTED') {
          setPct(100)
          setStatus(`入湖完成（共 ${entries.length} 个文件，${size(totalBytes)}）`)
          onDone()
          return
        }
        if (['FAILED', 'CONFLICT', 'CANCELLED', 'EXPIRED'].includes(st)) {
          throw new Error(det.task.error_message || `入湖任务状态：${st}`)
        }
      }
      throw new Error('等待入湖超时，请到「我的传输」查看进度')
    } catch (e) {
      onError(e instanceof Error ? e.message : '分片上传失败')
      setStatus('')
    } finally {
      setBusy(false)
    }
  }

  return (
    <div
      className={`chunkDropZone ${dragging ? 'dragging' : ''}`}
      onDragOver={(e) => {
        e.preventDefault()
        setDragging(true)
      }}
      onDragLeave={() => setDragging(false)}
      onDrop={(e) => {
        e.preventDefault()
        setDragging(false)
        const files = Array.from(e.dataTransfer.files || [])
        if (files.length) void uploadFiles(files)
      }}
      style={{
        border: `1.5px dashed ${dragging ? '#2563eb' : '#cbd5e1'}`,
        borderRadius: 10,
        padding: '12px 16px',
        marginTop: 10,
        background: dragging ? '#eff6ff' : '#f8fafc',
        display: 'flex',
        flexWrap: 'wrap',
        alignItems: 'center',
        justifyContent: 'space-between',
        gap: 10,
      }}
    >
      <div style={{ display: 'flex', alignItems: 'center', gap: 10, fontSize: 13 }}>
        <UploadCloud size={18} />
        <span>
          {busy ? status : '支持大文件（突破 64 MiB）并发分片上传与目录拖拽上传（8 MiB/块，3 路并发）'}
        </span>
      </div>
      <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
        {busy ? (
          <>
            <span style={{ fontSize: 12, color: '#2563eb', fontWeight: 600 }}>{pct}%</span>
            <button type="button" className="btn ghost sm" onClick={() => { cancelRef.current = true }}>
              <X size={14} /> 取消
            </button>
          </>
        ) : (
          <>
            <input
              ref={fileInputRef}
              type="file"
              multiple
              style={{ display: 'none' }}
              onChange={(e) => {
                const fl = Array.from(e.target.files || [])
                e.target.value = ''
                if (fl.length) void uploadFiles(fl)
              }}
            />
            <input
              ref={dirInputRef}
              type="file"
              multiple
              style={{ display: 'none' }}
              {...({ webkitdirectory: '', directory: '' } as Record<string, string>)}
              onChange={(e) => {
                const fl = Array.from(e.target.files || [])
                e.target.value = ''
                if (fl.length) void uploadFiles(fl)
              }}
            />
            <button type="button" className="btn sm" onClick={() => fileInputRef.current?.click()}>
              <UploadCloud size={14} /> 大文件分片上传
            </button>
            <button type="button" className="btn ghost sm" onClick={() => dirInputRef.current?.click()}>
              <FolderUp size={14} /> 选择目录上传
            </button>
          </>
        )}
      </div>
    </div>
  )
}
