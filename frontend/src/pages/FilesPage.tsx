import './Files.css'
import { useEffect, useRef, useState } from 'react'
import { Link, useSearchParams } from 'react-router'
import { LIST_LIMIT, useFiles } from '../api/processor'
import type { Artifact, TrackedFile } from '../api/types'
import { countText } from '../ui/text'
import { Badge, Findings, Loaded, Time } from '../ui/ui'
import { withParam } from '../ui/params'

const SEARCH_DELAY_MS = 300

export function FilesPage() {
  const [params, setParams] = useSearchParams()
  // The address holds the filters, so a filtered list can be reloaded and shared.
  const q = params.get('q') ?? ''
  const sensitive = params.get('sensitive') === 'true'
  const files = useFiles({ q, sensitive })

  // The box shows each letter at once. The address, and so the request, waits for a pause in typing.
  const [text, setText] = useState(q)
  const applied = useRef(q)
  useEffect(() => {
    if (text === applied.current) return
    const timer = setTimeout(() => {
      applied.current = text
      setParams(withParam('q', text), { replace: true })
    }, SEARCH_DELAY_MS)
    return () => clearTimeout(timer)
  }, [text, setParams])
  // The address can also change without typing: the Back button, or "Files" in the top bar.
  useEffect(() => {
    if (q === applied.current) return
    applied.current = q
    setText(q)
  }, [q])

  return (
    <>
      <h1>Files</h1>
      <p className="lead">Every S3 file the system has seen, showing its newest version. Open one to see where its data came from and where it went.</p>
      <div className="filters">
        <label className="field files-search">
          <span>Search by bucket or file name</span>
          <input type="search" value={text} onChange={(event) => setText(event.target.value)} />
        </label>
        <label className="check">
          <input type="checkbox" checked={sensitive}
            onChange={(event) => setParams(withParam('sensitive', event.target.checked ? 'true' : ''), { replace: true })} />
          Only files with sensitive data
        </label>
      </div>
      <Loaded query={files}>
        {(rows) => {
          if (rows.length > 0) {
            return (
              <>
                {rows.length === LIST_LIMIT && <p className="muted">Only the latest {LIST_LIMIT} files are shown.</p>}
                <FileTable files={rows} />
              </>
            )
          }
          if (files.isPlaceholderData) return <p className="muted" role="status">Loading…</p>
          if (q || sensitive) {
            return <p className="notice">No files match. <button onClick={() => setParams({}, { replace: true })}>Clear filters</button></p>
          }
          return <p className="notice">No files yet. Upload one in the <Link to="/playground">Playground</Link>, and it appears here.</p>
        }}
      </Loaded>
    </>
  )
}

const FileTable = ({ files }: { files: TrackedFile[] }) => (
  <div className="table">
    <table className="files">
      <thead>
        <tr><th>File</th><th>What was found</th><th>Scan</th><th>Versions</th><th>Movement</th><th>Last change</th></tr>
      </thead>
      <tbody>
        {files.map((file) => (
          <tr key={file.id}>
            <td className="files-name">
              <Link to={`/files/${file.id}`}>{file.key}</Link>
              <span className="files-under">{file.bucket} <BucketBadge label={file.bucket_label} /></span>
            </td>
            <td><Found item={file} /></td>
            <td className="files-scan"><ScanStatus status={file.scan_status} /></td>
            <td>{countText(file.versions, 'version')}</td>
            <td className="files-moved">{file.moved_to === 0 ? <span className="muted">No known moves</span> : countText(file.moved_to, 'known move')}</td>
            <td className="files-change">
              {file.person_id}
              <span className="files-under muted"><Time at={file.created_at} /></span>
              {file.deleted_at && <span className="files-under"><Deleted at={file.deleted_at} /></span>}
            </td>
          </tr>
        ))}
      </tbody>
    </table>
  </div>
)

export const BucketBadge = ({ label }: { label: TrackedFile['bucket_label'] }) => (
  <Badge tone={label === 'public' ? 'high' : 'neutral'}>{label === 'public' ? 'Public' : 'Private'}</Badge>
)

export const Deleted = ({ at }: { at: string }) => <><Badge tone="neutral">Deleted</Badge> <span className="muted"><Time at={at} /></span></>

/** A file that was not scanned may still hold sensitive data, so "Nothing sensitive" would be wrong for it. */
export const Found = ({ item }: { item: Pick<Artifact, 'scan_status' | 'findings'> }) =>
  item.scan_status === 'SCANNED' ? <Findings findings={item.findings} /> : <span className="muted">Not known</span>

const SCAN_TEXT: Record<Artifact['scan_status'], [name: string, reason?: string]> = {
  SCANNED: ['Scanned'],
  SKIPPED: ['Skipped', 'Not a CSV, JSON or TXT file, or larger than 10 MB'],
  FAILED: ['Failed', 'Could not be fetched yet, retrying'],
}

export function ScanStatus({ status }: { status: Artifact['scan_status'] }) {
  const [name, reason] = SCAN_TEXT[status]
  return <>{name}{reason && <span className="files-under muted">{reason}</span>}</>
}
