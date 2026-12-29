import './Files.css'
import { useQuery } from '@tanstack/react-query'
import type { ReactNode } from 'react'
import { Link, useParams } from 'react-router'
import { HttpError, request, withQuery } from '../api/http'
import { POLL_MS, useArtifact, useLineage } from '../api/processor'
import type { Artifact } from '../api/types'
import { LineageView } from '../lineage/LineageView'
import { NoSource } from '../lineage/NoSource'
import { Fact, Loaded, Time } from '../ui/ui'
import { BucketBadge, Deleted, Found, ScanStatus } from './FilesPage'

/** One version of a file. The address holds an artifact ID, so it can also be an AI prompt. */
export function FilePage() {
  const { id } = useParams()
  const artifact = useArtifact(id)
  const status = artifact.error instanceof HttpError ? artifact.error.status : undefined

  return (
    <>
      <p><Link to="/files">All files</Link></p>
      {status === 400 && <Problem title="This address is not valid">A file address ends with an ID such as 3f2b8c1e-5d47-4a9b-8e21-7c6f0d9a1b34. Check that it was copied completely.</Problem>}
      {status === 404 && <Problem title="File not found">Nothing is stored with the ID <code>{id}</code>. If the file was uploaded a moment ago, it appears here once its event has been processed.</Problem>}
      {status !== 400 && status !== 404 && <Loaded query={artifact}>{(found) => <Details artifact={found} />}</Loaded>}
    </>
  )
}

const Problem = ({ title, children }: { title: string; children: ReactNode }) => (
  <>
    <h1>{title}</h1>
    <p className="lead" role="alert">{children}</p>
  </>
)

function Details({ artifact }: { artifact: Artifact }) {
  const { bucket, key } = artifact
  const isFile = bucket !== null && key !== null
  return (
    <>
      <h1 className="files-title">{isFile ? key : 'AI prompt'}</h1>
      <p className="lead">
        {isFile
          ? <>One version of a file in {bucket} {artifact.bucket_label && <BucketBadge label={artifact.bucket_label} />}</>
          : 'A prompt that was sent to the AI gateway. Its text is stored only in redacted form, with the event.'}
      </p>
      <div className="stack">
        <section className="panel">
          <h2>{isFile ? 'About this version' : 'About this prompt'}</h2>
          <dl className="files-facts">
            <Fact name="What was found"><Found item={artifact} /></Fact>
            {isFile && <Fact name="Scan"><ScanStatus status={artifact.scan_status} /></Fact>}
            <Fact name={isFile ? 'Created by' : 'Sent by'}>{artifact.person_id}</Fact>
            <Fact name={isFile ? 'Created' : 'Sent'}><Time at={artifact.created_at} /></Fact>
            {artifact.deleted_at && <Fact name="Status"><Deleted at={artifact.deleted_at} /></Fact>}
            {artifact.version_id && <Fact name="S3 version ID"><code>{artifact.version_id}</code></Fact>}
            <Fact name="Event ID"><code>{artifact.event_id}</code></Fact>
          </dl>
        </section>
        {isFile && <Versions bucket={bucket} fileKey={key} currentId={artifact.id} />}
        <section className="panel">
          <h2>Where it came from and where it went</h2>
          <Movement artifact={artifact} />
        </section>
      </div>
    </>
  )
}

function Versions({ bucket, fileKey, currentId }: { bucket: string; fileKey: string; currentId: string }) {
  const path = withQuery('/api/artifacts', { bucket, key: fileKey })
  const versions = useQuery({ queryKey: [path], queryFn: () => request<Artifact[]>(path), refetchInterval: POLL_MS })
  return (
    <section className="panel">
      <h2>Versions of this file</h2>
      <Loaded query={versions}>
        {(rows) => rows.length <= 1 ? <p className="muted">This is the only version.</p> : (
          <ol className="files-versions">
            {rows.map((version, index) => {
              const isCurrent = version.id === currentId
              return (
                <li key={version.id} aria-current={isCurrent || undefined}>
                  <span>
                    {isCurrent ? <strong><Time at={version.created_at} /></strong> : <Link to={`/files/${version.id}`}><Time at={version.created_at} /></Link>}
                    {index === 0 && ' (newest)'}
                    {isCurrent && ' (shown here)'}
                  </span>
                  <span>{version.person_id}</span>
                  <span><Found item={version} /></span>
                  {version.deleted_at && <span><Deleted at={version.deleted_at} /></span>}
                </li>
              )
            })}
          </ol>
        )}
      </Loaded>
    </section>
  )
}

function Movement({ artifact }: { artifact: Artifact }) {
  return (
    <Loaded query={useLineage(artifact.id)}>
      {(lineage) => lineage.edges.length > 0 ? <LineageView lineage={lineage} /> : (
        <NoSource eventId={artifact.event_id} pending={lineage.pending}>
          No links found so far. This may be the original, or a download or copy may not have been reported yet. A link then appears here by itself.
        </NoSource>
      )}
    </Loaded>
  )
}
