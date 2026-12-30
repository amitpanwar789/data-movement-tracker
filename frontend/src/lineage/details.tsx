// What is shown below the graph for the selected file, prompt or link.
import { Link, useMatch } from 'react-router'
import { useArtifact } from '../api/processor'
import type { Artifact, LineageEdge, LineageNode } from '../api/types'
import { CONFIDENCE_TEXT, METHOD_TEXT, personName, scanText } from '../ui/text'
import { Findings, Loaded, Time } from '../ui/ui'

const CONFIDENCE_REASON: Record<LineageEdge['confidence'], string> = {
  CERTAIN: 'AWS recorded where the copy came from, so nothing is guessed.',
  HIGH: 'The content is the same and the same person downloaded it in the 24 hours before. The only doubt is that another file with this content could be the real source.',
  PROBABLE: 'The person and most of the content match, but the same content could have come from another file.',
  POSSIBLE: 'The person matches, but only a smaller part of the content. It could also be common content, such as a template or a table with few different values.',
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

  if (method === 'SIMILAR_CONTENT') {
    const { share_of_new: known = 0, share_of_old: taken = 0, compared } = evidence
    return (
      <>
        {download} {percent(known)} of the {compared === 'TABLE' ? 'table' : 'text'} in the new file is also in the downloaded file, and {percent(taken)} of
        the downloaded file is in the new one.
      </>
    )
  }

  const { shared_values: shared, child_values: total } = evidence
  if (shared === undefined || !total) return download
  return (
    <>
      {download} {shared} of the {total} sensitive values in {isPrompt ? 'the prompt' : 'the new file'} ({percent(shared / total)}) are also in the downloaded file.
    </>
  )
}

/** Rounded down, so that 99.9% never reads as "all of it". */
const percent = (share: number) => `${Math.floor(100 * share)}%`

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
        <div><dt>Found in it</dt><dd>{artifact.scan_status === 'SCANNED' ? <Findings findings={artifact.findings} /> : 'Not known, because its text is not known'}</dd></div>
        <div><dt>{isFile ? 'Uploaded or copied by' : 'Sent by'}</dt><dd>{artifact.person_id}</dd></div>
        <div><dt>Time</dt><dd><Time at={artifact.created_at} /></dd></div>
        {isFile && <div><dt>Bucket</dt><dd>{artifact.bucket}, {artifact.bucket_label}</dd></div>}
        <div><dt>Scan</dt><dd>{scanText(artifact).filter(Boolean).join('. ')}</dd></div>
        {artifact.media_type && <div><dt>Type</dt><dd>{artifact.media_type}</dd></div>}
        {isFile && <div><dt>Deleted</dt><dd>{artifact.deleted_at ? <Time at={artifact.deleted_at} /> : 'No'}</dd></div>}
      </dl>
      {isFile && !isOnFilePage && <p><Link to={filePage} target={target}>Open this file's page{target && ' (new tab)'}</Link></p>}
    </>
  )
}
