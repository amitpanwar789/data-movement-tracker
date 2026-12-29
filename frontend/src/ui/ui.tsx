// Small building blocks shared by every screen.
import type { ReactNode } from 'react'
import { type Decision, type Finding, type Severity } from '../api/types'
import { DECISION_TEXT, SEVERITY_TEXT, findingText } from './text'

export type Tone = 'critical' | 'high' | 'medium' | 'good' | 'neutral'

export function Badge({ tone, children }: { tone: Tone; children: ReactNode }) {
  return <span className={`badge ${tone}`}>{children}</span>
}

const SEVERITY_TONE: Record<Severity, Tone> = { CRITICAL: 'critical', HIGH: 'high', MEDIUM: 'medium', LOW: 'neutral' }

export const SeverityBadge = ({ severity }: { severity: Severity }) => (
  <Badge tone={SEVERITY_TONE[severity]}>{SEVERITY_TEXT[severity]}</Badge>
)

export const DecisionBadge = ({ decision }: { decision: Decision }) => (
  <Badge tone={decision === 'BLOCK' || decision === 'REDACT' ? 'good' : 'neutral'}>{DECISION_TEXT[decision]}</Badge>
)

export function Findings({ findings }: { findings: Finding[] }) {
  return findings.length === 0 ? <span className="muted">Nothing sensitive</span> : <>{findings.map(findingText).join(', ')}</>
}

const DATE_TIME = new Intl.DateTimeFormat('en-GB', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit', second: '2-digit' })

/** In the viewer's own time zone; the full value is in the tooltip. */
export const Time = ({ at }: { at: string }) => <time dateTime={at} title={at}>{DATE_TIME.format(new Date(at))}</time>

/** One row of a <dl>. */
export const Fact = ({ name, children }: { name: string; children: ReactNode }) => <div><dt>{name}</dt><dd>{children}</dd></div>

type Option = { value: string; label: string }

export function Select({ label, value, options, onChange }: { label: string; value: string; options: Option[]; onChange: (value: string) => void }) {
  return (
    <label className="field">
      <span>{label}</span>
      <select value={value} onChange={(event) => onChange(event.target.value)}>
        {options.map((option) => <option key={option.value} value={option.value}>{option.label}</option>)}
      </select>
    </label>
  )
}

type Query<T> = { data: T | undefined; error: Error | null; errorUpdateCount: number }

/**
 * Shows loading, failure and data the same way everywhere. If a refresh fails, the last data stays
 * visible under a warning, because old data with a warning is more useful than none.
 */
export function Loaded<T>({ query, children }: { query: Query<T>; children: (data: T) => ReactNode }) {
  if (query.data === undefined) {
    // Each new attempt clears the error, but not this count. Without it the two messages would take turns.
    if (query.errorUpdateCount === 0) return <p className="muted" role="status">Loading…</p>
    return <p className="notice error" role="alert">Could not load this from the backend. Trying again every few seconds.</p>
  }
  return (
    <>
      {query.error && <p className="notice error" role="alert">The backend is not answering. This is the last data received.</p>}
      {children(query.data)}
    </>
  )
}
