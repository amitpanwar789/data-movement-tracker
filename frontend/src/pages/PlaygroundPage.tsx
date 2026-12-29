import { useState } from 'react'
import '../playground/playground.css'
import { ScenarioView } from '../playground/ScenarioView'
import { SCENARIOS } from '../playground/scenarios'

export function PlaygroundPage() {
  const [open, setOpen] = useState(SCENARIOS[0]!.id)
  const [restarts, setRestarts] = useState<Record<string, number>>({})
  return (
    <>
      <h1>Playground</h1>
      <p className="lead">
        Press the buttons and follow real events through the running components. All data is generated, and the simulator that stands in for AWS is only for demos.
      </p>
      <div className="play-scenarios" role="group" aria-label="Scenarios">
        {SCENARIOS.map(({ id, title }) => (
          <button key={id} aria-pressed={id === open} onClick={() => setOpen(id)}>{title}</button>
        ))}
      </div>
      {SCENARIOS.map((scenario) => {
        const restart = restarts[scenario.id] ?? 0
        return (
          // A new key throws the old run away and starts a fresh one.
          <ScenarioView
            key={`${scenario.id}-${restart}`}
            scenario={scenario}
            active={scenario.id === open}
            restarted={restart > 0}
            onRestart={() => setRestarts({ ...restarts, [scenario.id]: restart + 1 })}
          />
        )
      })}
    </>
  )
}
