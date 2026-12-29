// What is shown below the graph for the selected file, prompt or link.
import { Link, useMatch } from 'react-router'
import { useArtifact } from '../api/processor'
import type { Artifact, LineageEdge, LineageNode } from '../api/types'
import { CONFIDENCE_TEXT, METHOD_TEXT, personName } from '../ui/text'
import { Findings, Loaded, Time } from '../ui/ui'

const CONFIDENCE_REASON: Record<LineageEdge['confidence'], string> = {
  CERTAIN: 'AWS recorded where the copy came from, so nothing is guessed.',
  HIGH: 'The content is identical and the same person downloaded it in the 24 hours before. The only doubt is that another identical file could be the real source.',
  PROBABLE: 'The person and the values match, but the same values could have come from another file.',
}

type LinkProps = { edge: LineageEdge; parent: LineageNode; child: LineageNode }

export function LinkDetails({ edge, parent, child }: LinkProps) {
  return (
    <>
      <h3>{METHOD_TEXT[edge.method]}: why we believe this link</h3>
      <p><Reason edge={edge} parent={parent} child={child} /></p>
      <p><strong>{CONFIDENCE_TEXT[edge.confidence]} confidence.</strong> {CONFIDENCE_REASON[edge.confidence]}</p>
    </>
  )
}

/** The evidence as a sentence. */
function Reason({ edge: { method, evidence }, parent, child }: LinkProps) {
  const person = personName(child.person_id)
  const source = <strong>{parent.label}</strong>
  const isPrompt = child.kind === 'PROMPT'
  const result = isPrompt ? 'the prompt' : <strong>{child.label}</strong>

  if (method === 'DIRECT_COPY') return <>{person} copied {source} to {result}. The S3 copy event names the source file.</>

  // A link is only made to a file that the child's creator downloaded first.
  const download = <>{person} downloaded {source}{evidence.read_at && <> on <Time at={evidence.read_at} /></>}, before {isPrompt ? 'sending' : 'uploading'} {result}.</>
  if (method === 'SAME_CONTENT') return <>{download} Both have exactly the same content.</>

  const { shared_values: shared, child_values: total } = evidence
  if (shared === undefined || !total) return download
  return (
    <>
      {download} {shared} of the {total} sensitive values in {isPrompt ? 'the prompt' : 'the new file'} ({Math.floor((100 * shared) / total)}%) are also in the downloaded file.
    </>
  )
}

export function NodeDetails({ node }: { node: LineageNode }) {
  const artifact = useArtifact(node.id)
  return (
    <>
      <h3>{node.label}</h3>
      <Loaded query={artifact}>{(data) => <ArtifactFacts artifact={data} />}</Loaded>
    </>
  )
}

function ArtifactFacts({ artifact }: { artifact: Artifact }) {
  const isFile = artifact.kind === 'S3_OBJECT'
  const filePage = `/files/${artifact.id}`
  const isOnFilePage = useMatch(filePage) !== null
  // Leaving the Playground would lose the progress of its scenario.
  const target = useMatch('/playground') ? '_blank' : undefined
  return (
    <>
      <dl className="lineage-facts">
        <div><dt>Found in it</dt><dd>{artifact.scan_status === 'SCANNED' ? <Findings findings={artifact.findings} /> : 'Not known, because it is not scanned'}</dd></div>
        <div><dt>{isFile ? 'Uploaded or copied by' : 'Sent by'}</dt><dd>{artifact.person_id}</dd></div>
        <div><dt>Time</dt><dd><Time at={artifact.created_at} /></dd></div>
        {isFile && <div><dt>Bucket</dt><dd>{artifact.bucket}, {artifact.bucket_label}</dd></div>}
        <div><dt>Scan</dt><dd>{SCAN_TEXT[artifact.scan_status]}</dd></div>
        {isFile && <div><dt>Deleted</dt><dd>{artifact.deleted_at ? <Time at={artifact.deleted_at} /> : 'No'}</dd></div>}
      </dl>
      {isFile && !isOnFilePage && <p><Link to={filePage} target={target}>Open this file's page{target && ' (new tab)'}</Link></p>}
    </>
  )
}

const SCAN_TEXT: Record<Artifact['scan_status'], string> = {
  SCANNED: 'Scanned',
  SKIPPED: 'Skipped. Only csv, json and txt files up to 10 MB are scanned.',
  FAILED: 'The file could not be fetched. The scan is tried again until it works.',
}
