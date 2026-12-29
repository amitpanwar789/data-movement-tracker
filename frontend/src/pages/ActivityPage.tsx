import './Activity.css'
import { useState } from 'react'
import { Link, useSearchParams } from 'react-router'
import { LIST_LIMIT, useAlerts, useEvents, usePeople } from '../api/processor'
import type { Action, TrackedEvent } from '../api/types'
import { ACTION_TEXT, DECISION_TEXT, countText, findingText, personName } from '../ui/text'
import { withParam } from '../ui/params'
import { Fact, Loaded, Select, Time } from '../ui/ui'

export function ActivityPage() {
  const [params, setParams] = useSearchParams()
  // The address holds the filters, so a filtered list can be reloaded and shared.
  const person = params.get('person') ?? undefined
  const action = toAction(params.get('action'))
  const events = useEvents({ person, action })
  const people = usePeople().data ?? []
  // Open rows are remembered by event ID, so polling and new rows do not close them.
  const [open, setOpen] = useState<string[]>([])

  const setFilter = (name: string, value: string) => setParams(withParam(name, value), { replace: true })
  const toggle = (id: string) => setOpen(open.includes(id) ? open.filter((other) => other !== id) : [...open, id])

  // A person from the address may not be in the list (yet), but the filter must still show it.
  const choices = person && !people.includes(person) ? [...people, person] : people
  const filtered = person !== undefined || action !== undefined

  return (
    <>
      <h1>Activity</h1>
      <p className="lead">
        Every event, latest first by the time it happened. Some arrive late: CloudTrail usually reports an S3 event minutes after
        it happened, so a new row can appear further down.
      </p>
      <div className="filters">
        <Select label="Person" value={person ?? ''} onChange={(value) => setFilter('person', value)}
          options={[{ value: '', label: 'Everyone' }, ...choices.map((id) => ({ value: id, label: id }))]} />
        <Select label="Action" value={action ?? ''} onChange={(value) => setFilter('action', value)}
          options={[{ value: '', label: 'All actions' }, ...Object.entries(ACTION_TEXT).map(([value, label]) => ({ value, label }))]} />
      </div>
      <Loaded query={events}>
        {(rows) => {
          // The key starts a fresh list for each filter, so its first rows do not count as new.
          const key = events.isPlaceholderData ? 'old rows' : `${person} ${action}`
          return (
            <>
              {rows.length === 0 && (events.isPlaceholderData ? <p className="muted" role="status">Loading…</p> : filtered ? (
                <p className="notice">No events match these filters. <button onClick={() => setParams({}, { replace: true })}>Clear filters</button></p>
              ) : (
                <p className="notice">Nothing has happened yet. Upload a file or send a prompt in the <Link to="/playground">Playground</Link>, and it appears here.</p>
              ))}
              {rows.length === LIST_LIMIT && <p className="muted">Only the latest {LIST_LIMIT} events are shown.</p>}
              <EventList key={key} events={rows} open={open} onToggle={toggle} />
            </>
          )
        }}
      </Loaded>
    </>
  )
}

function EventList({ events, open, onToggle }: { events: TrackedEvent[]; open: string[]; onToggle: (id: string) => void }) {
  // Set once, when the list appears. Any row that is not in it arrived while you were watching.
  const [first] = useState(() => new Set(events.map((event) => event.event_id)))
  return (
    <ol className="activity">
      {events.map((event) => {
        const id = event.event_id
        const isOpen = open.includes(id)
        const late = lateText(event)
        return (
          <li key={id} className={first.has(id) ? undefined : 'activity-new'}>
            <button className="activity-row" aria-expanded={isOpen} onClick={() => onToggle(id)}>
              <span className="activity-when"><Time at={event.occurred_at} /></span>
              <span className="activity-what">{eventSentence(event)}{late && <span className="activity-late">{late}</span>}</span>
            </button>
            {isOpen && <EventDetails event={event} />}
          </li>
        )
      })}
    </ol>
  )
}

const SOURCE_TEXT: Record<string, string> = { aws_s3: 'Amazon S3, reported by CloudTrail', ai_gateway: 'AI gateway' }

function EventDetails({ event }: { event: TrackedEvent }) {
  const rawId = event.payload.actor.raw_id
  return (
    <div className="activity-details">
      <dl>
        <Fact name="Event ID"><code>{event.event_id}</code></Fact>
        <Fact name="Source">{SOURCE_TEXT[event.source] ?? event.source}</Fact>
        <Fact name="Happened"><Time at={event.occurred_at} /></Fact>
        <Fact name="Arrived"><Time at={event.received_at} /></Fact>
        <Fact name="Raw identity"><code>{rawId}</code></Fact>
        <Fact name="Person">
          <strong>{event.person_id}</strong>
          <p className="muted">
            {rawId === event.person_id
              ? 'This identity is not listed in config/identities.yaml, so it is used as it is.'
              : `config/identities.yaml says this identity belongs to ${event.person_id}. This joins one person's activity in S3 and the AI gateway.`}
          </p>
        </Fact>
      </dl>
      {event.payload.prompt ? <PromptAlert eventId={event.event_id} /> : event.artifact_id && (
        <p><Link to={`/files/${event.artifact_id}`}>See this file and where it went</Link></p>
      )}
      <h2>The event that went through Kafka</h2>
      {event.payload.prompt && <p className="muted">Sensitive values are redacted from the text. The fingerprints are keyed hashes, used to match values without storing them.</p>}
      <pre tabIndex={0} aria-label="Event as JSON">{JSON.stringify(event.payload, null, 2)}</pre>
    </div>
  )
}

/** Most prompts raise no alert, so this usually shows nothing. */
function PromptAlert({ eventId }: { eventId: string }) {
  const alert = useAlerts({ event_id: eventId }).data?.[0]
  return alert ? <p><Link to={`/alerts/${alert.id}`}>See the alert this prompt raised</Link></p> : null
}

/** For example "Rahul copied prod-data/customers.csv to public-site/data.csv". */
function eventSentence({ action, person_id, payload }: TrackedEvent): string {
  const who = personName(person_id)
  const file = objectName(payload.resource)
  switch (action) {
    case 'OBJECT_UPLOADED': return `${who} uploaded ${file}`
    case 'OBJECT_READ': return `${who} downloaded ${file}`
    case 'OBJECT_COPIED': return `${who} copied ${objectName(payload.copy_source)} to ${file}`
    case 'OBJECT_DELETED': return `${who} deleted ${file}`
    case 'PROMPT_SUBMITTED': {
      const found = payload.prompt?.findings.map(findingText).join(', ') || 'nothing sensitive'
      const decision = payload.prompt ? `: ${DECISION_TEXT[payload.prompt.decision].toLowerCase()}` : ''
      return `${who} sent an AI prompt with ${found}${decision}`
    }
  }
}

const objectName = (object: TrackedEvent['payload']['resource']) => (object ? `${object.bucket}/${object.key}` : 'an unknown file')

/** For example "arrived 12 min later", or nothing when the event took only about a minute. */
function lateText(event: TrackedEvent): string | undefined {
  const minutes = Math.round((Date.parse(event.received_at) - Date.parse(event.occurred_at)) / 60_000)
  if (minutes <= 1) return undefined
  if (minutes < 60) return `arrived ${minutes} min later`
  const hours = Math.round(minutes / 60)
  return `arrived ${hours < 48 ? countText(hours, 'hour') : countText(Math.round(hours / 24), 'day')} later`
}


const toAction = (text: string | null) => (text !== null && Object.hasOwn(ACTION_TEXT, text) ? (text as Action) : undefined)
