// What the user sets before a step, with the rule that will apply to it.
import type { Decision } from '../api/types'
import { CONFIDENCE_TEXT, countText, policyText } from '../ui/text'
import { MIN_SHARED, type Prediction } from './rules'
import { EDIT_FILE_PANS } from './scenarios'
import type { ScenarioRun } from './useScenario'

function Slider({ label, max, value, onChange }: { label: string; max: number; value: number; onChange: (value: number) => void }) {
  return (
    <label className="field">
      <span className="play-slider">{label} <strong aria-hidden="true">{value}</strong></span>
      <input type="range" min={0} max={max} value={value} onChange={(event) => onChange(Number(event.target.value))} />
    </label>
  )
}

const CONFIDENCE = { SAME_CONTENT: CONFIDENCE_TEXT.HIGH, PII_OVERLAP: CONFIDENCE_TEXT.PROBABLE }

function LinkPrediction({ prediction: { link, reason } }: { prediction: Prediction }) {
  return (
    <p>
      <strong>{link ? `Should be linked, confidence ${CONFIDENCE[link].toLowerCase()}.` : 'Should not be linked.'}</strong> {reason}
    </p>
  )
}

export function EditControls({ run: { inputs, change, prediction } }: { run: ScenarioRun }) {
  return (
    <>
      <Slider label={`Values kept from the original ${EDIT_FILE_PANS}`} max={EDIT_FILE_PANS} value={inputs.keep} onChange={(keep) => change({ keep })} />
      <Slider label="New values added" max={200} value={inputs.add} onChange={(add) => change({ add })} />
      <div className="play-rule" role="group" aria-label="Prediction">
        <LinkPrediction prediction={prediction} />
        <p className="muted">
          The rule: the same hash is a link with high confidence. Otherwise at least {MIN_SHARED} shared PANs must make up at least half of the new file.
        </p>
      </div>
    </>
  )
}

const DECISION_PREDICTION: Record<Decision, string> = {
  ALLOW: 'Should be allowed, and sent unredacted.',
  ALERT: 'Should raise an alert, but be sent unredacted.',
  REDACT: 'Should be sent with the PANs redacted.',
  BLOCK: 'Should be blocked.',
}

export function PromptControls({ run, late }: { run: ScenarioRun; late: boolean }) {
  const { inputs, change, text, comparison, prediction, policy, policiesLoaded, valuesFailing } = run
  return (
    <>
      <Slider label="PANs pasted from the file" max={60} value={inputs.pasted} onChange={(pasted) => change({ pasted, text: null })} />
      <label className="field">
        <span>Prompt, which you can edit</span>
        <textarea rows={5} value={text} onChange={(event) => change({ text: event.target.value })} />
      </label>
      {inputs.text !== null && <p className="muted">Moving the slider replaces your text.</p>}
      {valuesFailing && <p className="notice error" role="alert">Could not get the file's values from the simulator. Trying again.</p>}
      <div className="play-rule" role="group" aria-label="Prediction">
        {policiesLoaded ? (
          <p>
            <strong>{DECISION_PREDICTION[policy?.action ?? 'ALLOW']}</strong> It has {countText(comparison.total, 'PAN')}.{' '}
            {policy ? `The policy: ${policyText(policy)}.` : 'No policy applies to that.'}
          </p>
        ) : <p>The policies are not loaded, so the decision cannot be predicted.</p>}
        <LinkPrediction prediction={prediction} />
        {late && prediction.link && <p>The link can only appear after the download log arrives.</p>}
        <p className="muted">The prediction looks at PANs only. The gateway also finds card and Aadhaar numbers.</p>
      </div>
    </>
  )
}
