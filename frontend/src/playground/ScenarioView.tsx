import { useEffect, useRef, useState } from 'react'
import { HttpError } from '../api/http'
import { useLineage } from '../api/processor'
import { LineageView } from '../lineage/LineageView'
import { Loaded } from '../ui/ui'
import { EditControls, PromptControls } from './Controls'
import type { Scenario, StepDef } from './scenarios'
import { Trace } from './Trace'
import { type DoneStep, useScenario } from './useScenario'

type Props = { scenario: Scenario; active: boolean; restarted: boolean; onRestart: () => void }

/** One run of one scenario. While another scenario is open it stays here, hidden, and keeps its progress. */
export function ScenarioView({ scenario: { steps, title, summary }, scenario, active, restarted, onRestart }: Props) {
  const run = useScenario(scenario)
  const { done, ready, sending, error } = run
  const [opened, setOpened] = useState<number | null>(null) // null: the latest step
  const shown = opened ?? done.length - 1
  const shownStep = done[shown]
  const shownDef = steps[shown]

  const logMissing = done.some((step) => step.log?.delivered === false && step.status !== 'stored')
  const newest = done.findLast((step) => step.event?.artifact_id)?.event?.artifact_id

  // The pressed button is gone once its step is done, so keyboard focus goes on to the result.
  const resultHeading = useRef<HTMLHeadingElement>(null)
  useEffect(() => {
    if (done.length > 0) resultHeading.current?.focus()
  }, [done.length])

  return (
    <section hidden={!active} aria-label={title}>
      <p className="lead">{summary}</p>
      <div className="play">
        <div className="panel">
          <div className="play-head">
            <h2>Steps</h2>
            <button autoFocus={restarted} onClick={onRestart}>Restart</button>
          </div>
          <ol className="play-steps">
            {steps.map((step, index) => {
              const result = done[index]
              if (result) {
                return (
                  <li key={step.title} className="done">
                    <button className="play-reopen" aria-pressed={index === shown} onClick={() => setOpened(index)}>
                      <span>{step.title}</span>
                      <span className="muted">{statusText(result)}</span>
                    </button>
                  </li>
                )
              }
              if (index > done.length) return <li key={step.title} className="muted">{step.title}</li>
              const nothingToSend = step.controls === 'prompt' && run.text.trim() === ''
              return (
                <li key={step.title} className={ready ? 'current' : undefined} aria-current={ready ? 'step' : undefined}>
                  <h3>{step.title}</h3>
                  <p>{step.explain}</p>
                  {step.controls && (
                    <fieldset disabled={sending}>
                      {step.controls === 'edit' ? <EditControls run={run} /> : <PromptControls run={run} late={logMissing} />}
                    </fieldset>
                  )}
                  {error && <p className="notice error" role="alert">{problemText(error, step)}</p>}
                  {/* Not disabled while sending, because that would lose the keyboard focus. runNext ignores a second press. */}
                  <button className="primary" disabled={(!ready && !sending) || nothingToSend} aria-disabled={sending} onClick={() => { setOpened(null); void run.runNext() }}>{step.button}</button>
                  {!ready && !sending && <p className="muted">Available once the step before it is stored.</p>}
                </li>
              )
            })}
          </ol>
          {done.length === steps.length && ready && <p>That was the last step. Restart to run it again.</p>}
        </div>

        {active && (
          <div className="stack">
            <section className="panel" aria-label="What happened">
              <h2 ref={resultHeading} tabIndex={-1}>What happened{shownDef && shownStep && `: ${shownDef.title}`}</h2>
              {shownDef && shownStep ? (
                <Trace
                  key={shown}
                  step={shownStep}
                  relinked={shownDef.relinks === undefined ? undefined : done[shownDef.relinks]}
                  logMissing={logMissing}
                  freshFrom={Math.max(...done.map((step) => step.storedAt))}
                />
              ) : <p className="muted">Press the button in step 1. Each component's real output appears here.</p>}
            </section>
            <section className="panel" aria-label="Lineage so far">
              <h2>Lineage so far</h2>
              {newest ? <NewestLineage key={newest} id={newest} /> : <p className="muted">No file is stored yet.</p>}
            </section>
          </div>
        )}
      </div>
    </section>
  )
}

function NewestLineage({ id }: { id: string }) {
  const lineage = useLineage(id)
  return <Loaded query={lineage}>{(data) => <LineageView lineage={data} />}</Loaded>
}

function statusText({ status, answer }: DoneStep): string {
  const text = { silent: 'No log exists', held: 'Log held back', waiting: 'Waiting to be stored', stored: 'Stored' }[status]
  return answer ? `${answer.outcome === 'blocked' ? 'Blocked' : 'Allowed'}. ${text}` : text
}

function problemText(error: Error, step: StepDef): string {
  if (step.relinks !== undefined && error instanceof HttpError && error.status === 404) {
    return 'The simulator no longer holds this log. It restarted, or it delivered the log and its answer got lost. Restart the scenario.'
  }
  const service = step.controls === 'prompt' ? 'gateway' : 'simulator'
  // fetch throws a TypeError if the connection fails. 502 and 504 come from the proxy in front of the service.
  if (error instanceof TypeError || (error instanceof HttpError && [502, 504].includes(error.status))) {
    return `No answer came back, so it may or may not have been done. Check that the ${service} is running. Trying again can do it twice.`
  }
  const reason = error.message.replace(/^./, (first) => first.toUpperCase()).replace(/\.$/, '')
  return `The ${service} did not do this. ${reason}. You can try again.`
}
