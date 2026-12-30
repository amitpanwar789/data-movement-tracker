// Calls that act on the system: the demo-only simulator, which stands in for AWS, and the AI gateway.
import { postJson, request, withQuery } from './http'
import type { Person, SimObject, Step } from './types'

export type Sample = 'policy.docx' | 'policy-edited.pdf'

export const simulator = {
  upload: (person: Person, target: SimObject, count: number) => postJson<Step>('/sim/uploads', { person, ...target, count }),
  uploadSample: (person: Person, target: SimObject, sample: Sample) => postJson<Step>('/sim/uploads', { person, ...target, sample }),
  copy: (person: Person, source: SimObject, target: SimObject) => postJson<Step>('/sim/copies', { person, source, target }),
  read: (person: Person, source: SimObject, hold = false) => postJson<Step>('/sim/reads', { person, source, hold }),
  edit: (person: Person, source: SimObject, target: SimObject, keep: number, add: number) =>
    postJson<Step>('/sim/edits', { person, source, target, keep, add }),
  release: (eventId: string) => postJson<Step>(`/sim/held/${encodeURIComponent(eventId)}/release`, {}),
  values: (source: SimObject, count: number) => request<string[]>(withQuery('/sim/values', { ...source, count })),
}

// LOCAL DEMO KEYS from config/gateway-keys.yaml. Rahul has none, so only these two can send prompts.
const DEMO_KEYS = { yash: 'demo-key-yash', xena: 'demo-key-xena' }
export type Prompter = keyof typeof DEMO_KEYS

export type PromptResult = { eventId: string | null } & (
  | { outcome: 'answered'; reply: string }
  | { outcome: 'blocked'; policyId: string; message: string }
  | { outcome: 'failed'; status: number; message: string }
)

type GatewayBody = {
  choices?: { message: { content: string } }[]
  error?: { policy_id?: string; message?: string }
}

/** Sends a prompt through the real gateway. A blocked prompt is a normal result here, not an exception. */
export async function sendPrompt(person: Prompter, text: string): Promise<PromptResult> {
  const response = await fetch('/gateway/v1/chat/completions', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${DEMO_KEYS[person]}` },
    body: JSON.stringify({ model: 'demo-model', messages: [{ role: 'user', content: text }] }),
  })
  // Set once the prompt is recorded, whether it was then sent or blocked.
  const eventId = response.headers.get('X-Event-Id')
  const body = (await response.json().catch(() => ({}))) as GatewayBody
  if (response.ok) return { eventId, outcome: 'answered', reply: body.choices?.[0]?.message.content ?? '' }
  const message = body.error?.message ?? `The gateway answered ${response.status}`
  if (response.status === 403 && body.error?.policy_id) {
    return { eventId, outcome: 'blocked', policyId: body.error.policy_id, message }
  }
  return { eventId, outcome: 'failed', status: response.status, message }
}
