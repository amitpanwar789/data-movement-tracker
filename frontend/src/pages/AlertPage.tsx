import type { ReactNode } from 'react'
import { Link, useParams } from 'react-router'
import { HttpError } from '../api/http'
import { useAlert, useArtifact, useEvent, usePolicies } from '../api/processor'
import type { AlertDetail } from '../api/types'
import { LineageView } from '../lineage/LineageView'
import { NoSource } from '../lineage/NoSource'
import { policyText } from '../ui/text'
import { DecisionBadge, Fact, Findings, Loaded, SeverityBadge, Time } from '../ui/ui'
import { actionMeaning, alertTitle, isPrompt } from './alertText'
import './Alerts.css'

export function AlertPage() {
  const { id } = useParams()
  const alert = useAlert(id)
  const status = alert.error instanceof HttpError ? alert.error.status : undefined
  if (status === 404) return <NoAlert>There is no alert with this id. The data may have been reset since the link was made.</NoAlert>
  if (status === 400) return <NoAlert>This address does not contain a valid alert id. Part of the link may be missing.</NoAlert>
  return <Loaded query={alert}>{(data) => <AlertView alert={data} />}</Loaded>
}

const NoAlert = ({ children }: { children: ReactNode }) => (
  <>
    <h1>Alert not found</h1>
    <p>{children}</p>
    <p><Link to="/alerts">Go to alerts</Link></p>
  </>
)

function AlertView({ alert }: { alert: AlertDetail }) {
  const policies = usePolicies().data
  const policy = policies?.find(({ id }) => id === alert.policy_id)
  const artifact = useArtifact(alert.artifact_id)
  const hasSource = alert.lineage.edges.some((edge) => edge.child_id === alert.artifact_id)

  return (
    <div className="stack">
      <header>
        <h1>{alertTitle(alert, policy)}</h1>
        {!isPrompt(alert) && <p className="alert-subject"><Link to={`/files/${alert.artifact_id}`}>{alert.artifact_label}</Link></p>}
      </header>

      <dl className="panel alert-facts">
        <Fact name="Severity"><SeverityBadge severity={alert.severity} /></Fact>
        <Fact name="Person">{alert.person_id}</Fact>
        <Fact name="Alert raised"><Time at={alert.created_at} /></Fact>
        <Fact name="Found in it"><Loaded query={artifact}>{({ findings }) => <Findings findings={findings} />}</Loaded></Fact>
        <Fact name="Policy">
          {policy ? policyText(policy) : <code>{alert.policy_id}</code>}
          {policies && !policy && <div className="muted">This policy is no longer in the policy file.</div>}
        </Fact>
        <Fact name="Action taken">
          <DecisionBadge decision={alert.action_taken} />
          <div className="muted">{actionMeaning(alert)}</div>
        </Fact>
      </dl>

      {isPrompt(alert) && <PromptText eventId={alert.event_id} />}

      <section className="panel">
        <h2>The path of the data</h2>
        {!hasSource && (
          <NoSource eventId={alert.event_id} pending={alert.lineage.pending}>
            No source is known yet. AWS often reports a download minutes late, and the link then appears here by itself. If it never does,
            the data came from outside the tracked buckets, or too little of it matched.
          </NoSource>
        )}
        <LineageView lineage={alert.lineage} />
      </section>
    </div>
  )
}

function PromptText({ eventId }: { eventId: string }) {
  const event = useEvent(eventId)
  return (
    <section className="panel">
      <h2>Prompt text</h2>
      <p className="muted">Sensitive values were replaced with their type before the prompt was stored. Only the first 2,000 characters are kept.</p>
      <Loaded query={event}>{({ payload }) => <pre className="alert-prompt">{payload.prompt?.redacted_text}</pre>}</Loaded>
    </section>
  )
}
