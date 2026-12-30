// Runs the steps of one scenario, one at a time, and watches the backend until each event is stored.
import { useQueries, useQuery } from '@tanstack/react-query'
import { useRef, useState } from 'react'
import { fetchEvent, usePolicies } from '../api/processor'
import { simulator } from '../api/simulator'
import type { TrackedEvent } from '../api/types'
import { type Expected, comparePrompt, matchingPolicy, predictFileLink, predictPromptLink } from './rules'
import { EDIT_FILE_PANS, type Inputs, type Result, type Scenario, customersFile } from './scenarios'

const ASK_AGAIN_MS = 500
const START: Inputs = { keep: 60, add: 20, pasted: 40, text: null }

/** What we know from sending a step. Only steps that can give a link have a prediction. */
type SentStep = Result & { sentAt: number; expected?: Expected }

/** silent: no log exists. held: the log is still kept back. waiting: sent, but not stored yet. */
export type Status = 'silent' | 'held' | 'waiting' | 'stored'
export type DoneStep = SentStep & {
  status: Status
  event: TrackedEvent | null
  storedAt: number // when this page first saw the stored event, 0 before that
  failing: boolean // the processor API does not answer
}

/** Until the first data, every new attempt clears the error for a moment, but not the count. */
const isFailing = (query: { data: unknown; error: Error | null; errorUpdateCount: number }) =>
  query.error !== null || (query.data === undefined && query.errorUpdateCount > 0)

/** A new folder for every run, so runs never touch each other's files. */
const newFolder = () => `play-${Math.random().toString(36).slice(2, 10).padEnd(8, '0')}`

export function useScenario({ steps }: Scenario) {
  const [folder] = useState(newFolder)
  const [inputs, setInputs] = useState(START)
  const [results, setResults] = useState<SentStep[]>([])
  const [sending, setSending] = useState(false)
  const [error, setError] = useState<Error | null>(null)
  const pressed = useRef(0) // steps sent, counted at once and not at the next render, so a double click cannot send twice

  // Delivering a late log later releases the earlier step too, because both have the same event ID.
  const isHeld = ({ eventId, log }: Result) =>
    log !== undefined && !results.some((other) => other.eventId === eventId && other.log?.delivered)

  // Ask for each event until it is there. An outage does not stop the asking.
  const answers = useQueries({
    queries: results.map((result, index) => ({
      queryKey: ['playground-event', result.eventId, index],
      queryFn: () => fetchEvent(result.eventId!),
      enabled: result.eventId !== null && !isHeld(result),
      refetchInterval: (query: { state: { data?: TrackedEvent | null } }) => (query.state.data ? false : ASK_AGAIN_MS),
      staleTime: Infinity,
      retry: false,
    })),
  })
  const done = results.map((result, index): DoneStep => {
    const answer = answers[index]!
    const event = answer.data ?? null
    const status = !result.eventId ? 'silent' : isHeld(result) ? 'held' : event ? 'stored' : 'waiting'
    return { ...result, status, event, storedAt: event ? answer.dataUpdatedAt : 0, failing: isFailing(answer) }
  })

  const hasPrompt = steps.some((step) => step.controls === 'prompt')
  const values = useQuery({
    queryKey: ['playground-values', folder],
    queryFn: () => simulator.values(customersFile(folder), 1000),
    enabled: hasPrompt && results.length > 0,
    refetchInterval: (query) => (query.state.data ? false : 2000),
    staleTime: Infinity,
    retry: false,
  })
  const text = inputs.text ?? (values.data ? `Summarise these customers: ${values.data.slice(0, inputs.pasted).join(', ')}` : '')

  const comparison = comparePrompt(text, values.data ?? [])
  const prediction = hasPrompt ? predictPromptLink(comparison) : predictFileLink(inputs.keep, inputs.add, EDIT_FILE_PANS)
  const policies = usePolicies().data
  const policy = matchingPolicy(policies ?? [], comparison.total)

  async function runNext() {
    if (pressed.current > results.length) return
    pressed.current = results.length + 1
    setSending(true)
    setError(null)
    const step = steps[results.length]!
    const decision = step.controls === 'prompt' && policies ? (policy?.action ?? 'ALLOW') : undefined
    const link = step.predicted ?? (step.controls && prediction)
    const expected = link && { link, decision }
    try {
      const result = await step.run({ folder, keep: inputs.keep, add: inputs.add, text, results })
      setResults([...results, { ...result, expected, sentAt: Date.now() }])
    } catch (failure) {
      setError(failure as Error)
      pressed.current = results.length // it may be tried again
    } finally {
      setSending(false)
    }
  }

  return {
    done, error, sending, runNext, text, comparison, prediction, policy, policiesLoaded: policies !== undefined,
    inputs, change: (changed: Partial<Inputs>) => setInputs({ ...inputs, ...changed }),
    valuesFailing: isFailing(values),
    /** The next step may start once everything before it is stored. */
    ready: !sending && done.every((step) => step.status !== 'waiting'),
  }
}
export type ScenarioRun = ReturnType<typeof useScenario>
