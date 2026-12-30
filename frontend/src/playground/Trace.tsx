// "What happened": one event on its way through the components, with the real data of each stage.
import { type ReactNode, useEffect, useState } from 'react'
import { Link } from 'react-router'
import { useAlerts, useArtifact, useLineage } from '../api/processor'
import type { PromptResult } from '../api/simulator'
import type { Artifact, Decision, LineageEdge, Step } from '../api/types'
import { ACTION_TEXT, CONFIDENCE_TEXT, DECISION_TEXT, METHOD_TEXT, personName } from '../ui/text'
import { Badge, Findings, Loaded, SeverityBadge } from '../ui/ui'
import type { Expected } from './rules'
import type { DoneStep } from './useScenario'

const SLOW_MS = 20_000

export type TraceProps = {
  step: DoneStep
  /** For a late download log: what may get its link now, instead of what this step created. */
  relinked?: DoneStep
  /** A download log is still held back, so a missing link is no surprise. */
  logMissing: boolean
  /** When the newest event was stored. Lineage fetched before that may miss a link that it added. */
  freshFrom: number
}

export function Trace({ step, relinked, logMissing, freshFrom }: TraceProps) {
  const { status, event, log, answer } = step
  if (status === 'silent') {
    return (
      <p>
        <strong>Nothing reached the system.</strong> There is no log, no event and no alert for this step. This is the gap that comparing the content has to close.
      </p>
    )
  }
  const stored = status === 'stored'
  const subject = relinked ?? step
  return (
    <>
      <ol className="play-stages">
        {log && <Stage title="CloudTrail log written" state="done"><LogText log={log} held={status === 'held'} /></Stage>}
        {answer && <Stage title="ai-gateway decision" state="done"><AnswerText answer={answer} redacted={event && event.payload.prompt?.decision === 'REDACT'} /></Stage>}
        <Stage title={log ? 's3-connector → Kafka → processor' : 'Kafka → processor'} state={stored ? 'done' : status === 'waiting' ? 'current' : 'next'}>
          {status === 'held' && <p>Nothing has arrived. These components do not know about the download.</p>}
          {status === 'waiting' && <Waiting step={step} />}
          {stored && event && (
            <>
              <p>
                Stored as “{ACTION_TEXT[event.action]}” by {personName(event.person_id)}, seen {((step.storedAt - step.sentAt) / 1000).toFixed(1)} s later.
              </p>
              <p className="muted">
                {log
                  ? 'This page can only see the stored event, so it confirms all three components together.'
                  : 'The gateway answers only after Kafka has the event, so this was the wait for the processor.'}
              </p>
            </>
          )}
        </Stage>
        <Stage title="Result" state={stored ? 'done' : 'next'}>
          {!stored && <p className="muted">Not known yet.</p>}
          {stored && event?.action === 'OBJECT_READ' && <ReadText late={relinked !== undefined} />}
          {stored && subject.event?.artifact_id && (
            <Outcome
              id={subject.event.artifact_id}
              eventId={subject.event.event_id}
              decision={subject.event.payload.prompt?.decision}
              expected={subject.expected}
              logMissing={logMissing}
              freshFrom={freshFrom}
            />
          )}
        </Stage>
      </ol>
      {log && <Raw title="CloudTrail record, as written to the inbox" value={log.record} />}
      {event && <Raw title="Standard event, as sent through Kafka and stored" value={event.payload} />}
    </>
  )
}

function Stage({ title, state, children }: { title: string; state: 'done' | 'current' | 'next'; children: ReactNode }) {
  return (
    <li className={state} aria-current={state === 'current' ? 'step' : undefined}>
      <h3>{title}</h3>
      {children}
    </li>
  )
}

const Raw = ({ title, value }: { title: string; value: unknown }) => (
  <details className="play-raw">
    <summary>{title}</summary>
    <pre tabIndex={0}>{JSON.stringify(value, null, 2)}</pre>
  </details>
)

function LogText({ log, held }: { log: Step; held: boolean }) {
  const record = log.record as {
    eventName?: string
    userIdentity?: { userName?: string }
    requestParameters?: { bucketName?: string; key?: string; 'x-amz-copy-source'?: string }
  }
  const { bucketName, key, 'x-amz-copy-source': source } = record.requestParameters ?? {}
  return (
    <>
      <p>{record.eventName} by {personName(record.userIdentity?.userName ?? 'unknown')}</p>
      <p><code>{bucketName}/{key}</code></p>
      {source && <p>Copied from <code>{source}</code></p>}
      {!log.delivered && <p>{held ? 'The simulator is holding this log back.' : 'The simulator held this log back, and delivered it later.'}</p>}
    </>
  )
}

/** redacted is null until the event is stored, because the gateway's answer does not say it. */
function AnswerText({ answer, redacted }: { answer: PromptResult; redacted: boolean | null }) {
  if (answer.outcome === 'blocked') {
    return (
      <>
        <p><Badge tone="good">Blocked</Badge></p>
        <p>By policy <code>{answer.policyId}</code>. Nothing was sent to the AI provider.</p>
        <p className="muted">Answer to Yash: “{answer.message}”</p>
      </>
    )
  }
  return (
    <>
      <p><Badge tone="neutral">Allowed</Badge></p>
      <p>Sent to the AI provider{redacted === null ? '' : redacted ? ', with the sensitive values redacted' : ' as written, with nothing redacted'}.</p>
      {answer.outcome === 'answered' ? <p>AI reply: “{answer.reply}”</p> : <p>But the AI provider failed: {answer.message}</p>}
    </>
  )
}

function Waiting({ step: { sentAt, failing, log } }: { step: DoneStep }) {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 500)
    return () => clearInterval(timer)
  }, [])
  const waited = now - sentAt
  return (
    <>
      <p>Not stored yet. Asking the processor <span aria-hidden="true">({Math.max(0, Math.floor(waited / 1000))} s)</span></p>
      <div role="status">
        {failing && <p>The processor API is not answering.</p>}
        {waited >= SLOW_MS && (
          <p>
            This takes unusually long. It is still waiting in Kafka or the processor is down; it will appear when the processor is back.
            {log && ' The s3-connector could also be down, and then the log waits in the inbox.'}
          </p>
        )}
      </div>
    </>
  )
}

const ReadText = ({ late }: { late: boolean }) => (
  <p>
    {late
      ? 'The late download is recorded, and the processor checked again what Yash created after it:'
      : 'The download is recorded. If Yash uploads or pastes matching content within 24 hours, this file is a possible source.'}
  </p>
)

const SCAN_TEXT: Partial<Record<Artifact['scan_status'], string>> = {
  PENDING: 'The file is not read yet…',
  FAILED: 'The file could not be read. The scan will be retried.',
  HASH_ONLY: 'Its text is not known',
}

function decisionVerdict(expected: Decision, actual: Decision): string {
  if (expected === actual) return `Correct: ${DECISION_TEXT[actual].toLowerCase()}, as expected.`
  return `Wrong: we expected “${DECISION_TEXT[expected]}”, but it was “${DECISION_TEXT[actual]}”.`
}

function linkVerdict(expected: LineageEdge['method'] | null, actual: LineageEdge['method'] | null, logMissing: boolean): string {
  if (expected === actual) return `Correct: ${actual ? 'linked' : 'no link'}, as expected.`
  if (logMissing) return 'No link yet, because the download log has not arrived.'
  return `Wrong: we expected ${expected ? `a link by “${METHOD_TEXT[expected]}”` : 'no link'}. The backend decides.`
}

type OutcomeProps = { id: string; eventId: string; decision?: Decision; expected?: Expected } & Pick<TraceProps, 'logMissing' | 'freshFrom'>

/** Everything the processor concluded about one file version or prompt. */
function Outcome({ id, eventId, decision, expected, logMissing, freshFrom }: OutcomeProps) {
  const artifact = useArtifact(id)
  const lineage = useLineage(id)
  const alerts = useAlerts({ event_id: eventId })
  const fresh = lineage.dataUpdatedAt >= freshFrom
  const data = artifact.data && lineage.data && alerts.data && fresh ? { artifact: artifact.data, lineage: lineage.data, alerts: alerts.data } : undefined
  const queries = [artifact, lineage, alerts]
  const error = queries.find((query) => query.error)?.error ?? null
  const errorUpdateCount = error ? 1 : Math.max(...queries.map((query) => (query.data ? 0 : query.errorUpdateCount)))
  return (
    <Loaded query={{ data, error, errorUpdateCount }}>
      {({ artifact, lineage, alerts }) => {
        const edge = lineage.edges.find((edge) => edge.child_id === id)
        const { shared_values, child_values, share_of_new } = edge?.evidence ?? {}
        // The scan decides about sensitive values, so without it "none" is not an answer yet.
        const failed = artifact.scan_status === 'FAILED' || artifact.scan_status === 'PENDING'
        const unknown = artifact.scan_status === 'FAILED' ? 'Not known until the scan works' : 'Not known until the file is read'
        // Links are added just after the event is stored, so "none" is not an answer yet either.
        const linking = !edge && lineage.pending ? 'Looking for the source…' : undefined
        return (
          <dl className="play-facts">
            <dt>{artifact.kind === 'PROMPT' ? 'The prompt contains' : 'Scan found'}</dt>
            <dd>{SCAN_TEXT[artifact.scan_status] ?? <Findings findings={artifact.findings} />}</dd>
            <dt>Came from</dt>
            <dd>
              {edge ? (
                <>
                  <code>{lineage.nodes.find((node) => node.id === edge.parent_id)?.label}</code>
                  <br />
                  {METHOD_TEXT[edge.method]}
                  {shared_values !== undefined && ` (${shared_values} of ${child_values})`}
                  {share_of_new !== undefined && ` (${Math.floor(100 * share_of_new)}% of the new file is known)`}, confidence {CONFIDENCE_TEXT[edge.confidence].toLowerCase()}
                </>
              ) : failed ? unknown : linking ?? 'No known source'}
            </dd>
            {expected && (
              <>
                <dt>Prediction</dt>
                <dd>
                  {expected.decision && decision && <div>{decisionVerdict(expected.decision, decision)}</div>}
                  <div>{failed ? unknown : linking ?? linkVerdict(expected.link.link, edge?.method ?? null, logMissing)}</div>
                </dd>
              </>
            )}
            <dt>Alert</dt>
            <dd>
              {alerts.length === 0 && (failed ? unknown : 'None')}
              {alerts.map((alert) => (
                <div key={alert.id}>
                  <SeverityBadge severity={alert.severity} /> <Link to={`/alerts/${alert.id}`} target="_blank">Open alert in a new tab</Link>
                  <br />
                  <code>{alert.policy_id}</code>
                </div>
              ))}
            </dd>
          </dl>
        )
      }}
    </Loaded>
  )
}
