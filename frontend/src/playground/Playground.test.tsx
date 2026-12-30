import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { http, HttpResponse } from 'msw'
import { beforeEach, expect, test, vi } from 'vitest'
import type { Alert, Artifact, Lineage, LineageEdge, Policy, SimObject, TrackedEvent } from '../api/types'
import { copyAlert, customers, policies, prompt, promptAlert, promptEvent, uploadEvent } from '../test/data'
import { openApp } from '../test/render'
import { onGet, server } from '../test/server'

const VALUES = Array.from({ length: 500 }, (_, n) => `ABCPE${1000 + n}F`)
const PROBABLE: Pick<LineageEdge, 'method' | 'confidence'> = { method: 'PII_OVERLAP', confidence: 'PROBABLE' }

/** Plays the simulator, the gateway and the processor. Tests change its fields to change its behaviour. */
let backend: ReturnType<typeof fakeBackend>
beforeEach(() => {
  backend = fakeBackend()
})

function fakeBackend() {
  const state = {
    sent: [] as { path: string; body: any }[],
    storing: true, linking: false, // false: the processor is down, so nothing new gets stored
    failNext: null as Response | null,
    answering: Promise.resolve() as Promise<unknown>, // the simulator and the gateway answer once this is done
    lineageAnswering: Promise.resolve() as Promise<unknown>,
    scanStatus: 'SCANNED' as Artifact['scan_status'],
    policies,
    link: null as (Pick<LineageEdge, 'method' | 'confidence'> & { evidence?: LineageEdge['evidence'] }) | null,
  }
  const events = new Map<string, TrackedEvent>()
  const artifacts = new Map<string, Artifact>()
  const alerts: Alert[] = []
  const edges: LineageEdge[] = []
  const held = new Map<string, TrackedEvent>()
  const idOf = (file: SimObject) => `file-${file.bucket}/${file.key}`

  const record = async (request: Request) => {
    state.sent.push({ path: new URL(request.url).pathname, body: await request.json() })
    const failure = state.failNext
    state.failNext = null
    await state.answering
    return { body: state.sent.at(-1)!.body, failure }
  }
  const addFile = (artifact: Artifact) => artifacts.set(artifact.id, artifact)
  const step = (eventName: string, action: TrackedEvent['action'], person: string, file: SimObject, delivered = true) => {
    const event_id = `s3:${state.sent.length}`
    const creates = action !== 'OBJECT_READ'
    const event = { ...uploadEvent, event_id, action, person_id: person, artifact_id: creates ? idOf(file) : null }
    ;(delivered ? events : held).set(event_id, event)
    if (creates) addFile({ ...customers, id: idOf(file), event_id, person_id: person, label: `${file.bucket}/${file.key}`, scan_status: state.scanStatus })
    return { event_id, delivered, record: { eventName, userIdentity: { userName: person }, requestParameters: { bucketName: file.bucket, key: file.key } } }
  }
  const linkTo = (parent_id: string, child_id: string) => state.link && edges.push({ evidence: {}, ...state.link, parent_id, child_id })

  const sim = (path: string, act: (body: any) => object) =>
    http.post(path, async ({ request }) => {
      const { body, failure } = await record(request)
      return failure ?? HttpResponse.json(act(body))
    })
  server.use(
    sim('/sim/uploads', ({ person, bucket, key, sample }) => {
      const result = step('PutObject', 'OBJECT_UPLOADED', person, { bucket, key })
      if (sample === 'policy-edited.pdf') linkTo([...artifacts.keys()][0]!, idOf({ bucket, key }))
      return result
    }),
    sim('/sim/copies', ({ person, source, target }) => {
      const result = step('CopyObject', 'OBJECT_COPIED', person, target)
      edges.push({ parent_id: idOf(source), child_id: idOf(target), method: 'DIRECT_COPY', confidence: 'CERTAIN', evidence: {} })
      if (target.bucket === 'public-site') alerts.push({ ...copyAlert, event_id: result.event_id })
      return result
    }),
    sim('/sim/reads', ({ person, source, hold }) => step('GetObject', 'OBJECT_READ', person, source, !hold)),
    sim('/sim/edits', ({ person, source, target }) => {
      const result = step('PutObject', 'OBJECT_UPLOADED', person, target)
      linkTo(idOf(source), idOf(target))
      return result
    }),
    http.post('/sim/held/:id/release', async ({ request, params }) => {
      const { failure } = await record(request)
      if (failure) return failure
      const event = held.get(String(params.id))!
      events.set(event.event_id, event)
      linkTo([...artifacts.keys()][0]!, prompt.id)
      return HttpResponse.json({ event_id: event.event_id, delivered: true, record: { eventName: 'GetObject' } })
    }),
    http.post('/gateway/v1/chat/completions', async ({ request }) => {
      const { body, failure } = await record(request)
      if (failure) return failure
      if (request.headers.get('Authorization') !== 'Bearer demo-key-yash') return HttpResponse.json({ error: { message: 'unknown gateway key' } }, { status: 401 })
      const count = new Set(body.messages[0].content.match(/ABCPE\d{4}F/g)).size
      const { action = 'ALLOW', min_count = 0 } = state.policies.find((policy) => policy.source === 'ai_gateway') ?? {}
      const decision = count >= min_count ? action : 'ALLOW'
      const blocked = decision === 'BLOCK'
      events.set(promptEvent.event_id, { ...promptEvent, payload: { ...promptEvent.payload, prompt: { ...promptEvent.payload.prompt!, decision } } })
      addFile({ ...prompt, findings: [{ data_type: 'IN_PAN', distinct_count: count }] })
      if (blocked) alerts.push(promptAlert)
      if (held.size === 0) linkTo([...artifacts.keys()][0]!, prompt.id)
      return blocked
        ? HttpResponse.json({ error: { policy_id: 'pan-in-prompt', message: 'the prompt was blocked' } }, { status: 403, headers: { 'X-Event-Id': promptEvent.event_id } })
        : HttpResponse.json({ choices: [{ message: { content: 'Hello from the AI' } }] }, { headers: { 'X-Event-Id': promptEvent.event_id } })
    }),
    http.get('/api/events/:id', ({ params }) => {
      const event = state.storing ? events.get(String(params.id)) : undefined
      return event ? HttpResponse.json(event) : HttpResponse.json({}, { status: 404 })
    }),
    http.get('/api/artifacts/:id', ({ params }) => HttpResponse.json(artifacts.get(String(params.id)))),
    http.get('/api/artifacts/:id/lineage', async ({ params }) => {
      await state.lineageAnswering
      const id = String(params.id)
      const path = [id]
      for (let edge; (edge = edges.find((edge) => edge.child_id === path[0])); ) path.unshift(edge.parent_id)
      return HttpResponse.json({
        artifact_id: id, pending: state.linking, nodes: state.linking ? [artifacts.get(id)!] : path.map((id) => artifacts.get(id)!), edges: state.linking ? [] : edges.filter((edge) => path.includes(edge.child_id)),
      } satisfies Lineage)
    }),
  )
  onGet('/api/alerts', (url) => alerts.filter((alert) => alert.event_id === url.searchParams.get('event_id')))
  onGet('/api/policies', () => state.policies)
  onGet('/sim/values', (url) => VALUES.slice(0, Number(url.searchParams.get('count'))))
  return state
}

const button = (name: string) => screen.findByRole('button', { name })
const happened = () => screen.getByRole('region', { name: 'What happened' })
const lineage = () => screen.getByRole('region', { name: 'Lineage so far' })
const prediction = () => screen.getByRole('group', { name: 'Prediction' })
const move = (slider: RegExp, value: number) => fireEvent.change(screen.getByRole('slider', { name: slider }), { target: { value } })
type User = ReturnType<typeof openApp>['user']

/** Presses each button as soon as the page allows it. */
async function press(user: User, ...names: string[]) {
  for (const name of names) {
    await waitFor(async () => expect(await button(name)).toBeEnabled(), { timeout: 3000 })
    await user.click(await button(name))
  }
}
async function openScenario(name: string) {
  const { user } = openApp('/playground')
  await user.click(await button(name))
  return user
}

test('copy to a public bucket: three requests in order, then a critical alert with a certain link', async () => {
  const { user } = openApp('/playground')
  await press(user, 'Upload the file')
  expect(await within(happened()).findByText('500 PANs')).toBeVisible()
  expect(within(happened()).getByText('No known source')).toBeVisible()
  await press(user, 'Copy to team-data', 'Copy to public-site')

  expect(await within(happened()).findByText('Critical')).toBeVisible()
  expect(within(happened()).getByRole('link', { name: /Open alert/ })).toHaveAttribute('href', `/alerts/${copyAlert.id}`)
  expect(within(happened()).getByText(/confidence certain/)).toBeVisible()
  expect(within(happened()).getByText('CopyObject by Rahul')).toBeVisible()

  const folder = backend.sent[0]!.body.key.split('/')[0]
  expect(folder).toMatch(/^play-[a-z0-9]{1,12}$/)
  const at = (bucket: string, name: string) => ({ bucket, key: `${folder}/${name}` })
  expect(backend.sent).toEqual([
    { path: '/sim/uploads', body: { person: 'xena', ...at('prod-data', 'customers.csv'), count: 500 } },
    { path: '/sim/copies', body: { person: 'rahul', source: at('prod-data', 'customers.csv'), target: at('team-data', 'temp.csv') } },
    { path: '/sim/copies', body: { person: 'rahul', source: at('team-data', 'temp.csv'), target: at('public-site', 'data.csv') } },
  ])
  expect(lineage()).not.toHaveTextContent('No file is stored yet')
  expect(screen.getByText(/That was the last step/)).toBeVisible()
})

test('the next step stays locked until the backend has stored the previous one, and earlier steps can be reopened', async () => {
  backend.storing = false
  const { user } = openApp('/playground')
  await press(user, 'Upload the file')
  expect(await button('Copy to team-data')).toBeDisabled()
  expect(within(happened()).getByText(/Not stored yet/)).toBeVisible()
  expect(within(happened()).getByText('Not known yet.')).toBeVisible()

  backend.storing = true
  await press(user, 'Copy to team-data')
  expect(await within(happened()).findByText('CopyObject by Rahul')).toBeVisible()
  await user.click(screen.getByRole('button', { name: /Xena uploads customers.csv/ }))
  expect(within(happened()).getByText('PutObject by Xena')).toBeVisible()
  await user.click(screen.getByText(/^CloudTrail record/))
  expect(within(happened()).getByText(/"eventName": "PutObject"/)).toBeVisible()
})

test('edit on a laptop: the prediction follows the sliders and is compared with the backend', async () => {
  backend.link = { method: 'SIMILAR_CONTENT', confidence: 'PROBABLE', evidence: { compared: 'TEXT', share_of_new: 0.754, share_of_old: 0.6 } }
  const user = await openScenario('Edit on a laptop, then upload')
  await press(user, 'Upload the file', 'Download the file', 'Edit the file')
  expect(within(happened()).getByText('Nothing reached the system.')).toBeVisible()
  expect(backend.sent).toHaveLength(2)

  move(/New rows added/, 0)
  move(/Rows kept/, 100)
  expect(prediction()).toHaveTextContent('Should be linked, confidence high. Nothing was changed')
  move(/Rows kept/, 9)
  expect(prediction()).toHaveTextContent('Should not be linked. 9 of its 9 rows come from the original (100%). The file is too short')
  move(/Rows kept/, 40)
  move(/New rows added/, 60)
  expect(prediction()).toHaveTextContent('Should be linked, confidence possible. 40 of its 100 rows come from the original (40%).')
  move(/Rows kept/, 60)
  move(/New rows added/, 20)
  expect(prediction()).toHaveTextContent('Should be linked, confidence probable. 60 of its 80 rows')

  await press(user, 'Upload report.csv')
  expect(await within(happened()).findByText('Correct: linked, as expected.')).toBeVisible()
  expect(within(happened()).getByText(/Similar content \(75% of the new file is known\), confidence probable/)).toBeVisible()
  expect(backend.sent.at(-1)).toMatchObject({
    path: '/sim/edits', body: { person: 'yash', keep: 60, add: 20, source: { bucket: 'prod-data' }, target: { bucket: 'team-data', key: expect.stringMatching(/report\.csv$/) } },
  })
})

test('says so when the backend decides differently from the prediction', async () => {
  const user = await openScenario('Edit on a laptop, then upload') // backend.link stays null
  await press(user, 'Upload the file', 'Download the file', 'Edit the file', 'Upload report.csv')
  expect(await within(happened()).findByText('Wrong: we expected a link by “Similar content”. The backend decides.')).toBeVisible()
})

test('a Word file that comes back as an edited PDF is linked by its text', async () => {
  backend.link = { method: 'SIMILAR_CONTENT', confidence: 'PROBABLE', evidence: { compared: 'TEXT', share_of_new: 0.889, share_of_old: 0.94 } }
  const user = await openScenario('Word file, edited and saved as PDF')
  await press(user, 'Upload the Word file', 'Download the file', 'Edit and save as PDF', 'Upload final.pdf')
  expect(await within(happened()).findByText('Correct: linked, as expected.')).toBeVisible()
  expect(within(happened()).getByText(/88% of the new file is known/)).toBeVisible()
  expect(backend.sent.map(({ body }) => body.sample)).toEqual(['policy.docx', undefined, 'policy-edited.pdf'])
})

test('paste into a prompt: 40 real values are blocked, and linked to the file', async () => {
  backend.link = PROBABLE
  const user = await openScenario('Paste into an AI prompt')
  await press(user, 'Upload the file', 'Download the file')
  const text = await screen.findByRole('textbox', { name: /Prompt/ })
  await waitFor(() => expect(text).toHaveValue(`Summarise these customers: ${VALUES.slice(0, 40).join(', ')}`))
  await press(user, 'Send the prompt')

  expect(await within(happened()).findByText('Blocked')).toBeVisible()
  expect(within(happened()).getByText('Kafka → processor')).toBeVisible()
  expect(await within(happened()).findByText('40 PANs')).toBeVisible()
  expect(within(happened()).getByText('Correct: linked, as expected.')).toBeVisible()
  expect(within(happened()).getByRole('link', { name: /Open alert/ })).toHaveAttribute('href', `/alerts/${promptAlert.id}`)
})

test('5 to 9 values are blocked without a link; fewer are allowed, and the edited text is what is sent', async () => {
  const user = await openScenario('Paste into an AI prompt')
  await press(user, 'Upload the file', 'Download the file')
  await waitFor(() => expect(prediction()).toHaveTextContent('It has 40 PANs'))
  move(/PANs pasted/, 7)
  expect(prediction()).toHaveTextContent('Should be blocked. It has 7 PANs. The policy: Blocks a prompt with 5 or more PANs.')
  expect(prediction()).toHaveTextContent('Should not be linked. Only 7')

  const text = screen.getByRole('textbox', { name: /Prompt/ })
  await user.clear(text)
  expect(await button('Send the prompt')).toBeDisabled()
  await user.type(text, `Who is ${VALUES[0]}?`)
  expect(prediction()).toHaveTextContent('Should be allowed, and sent unredacted. It has 1 PAN. No policy applies')
  await press(user, 'Send the prompt')

  expect(await within(happened()).findByText('AI reply: “Hello from the AI”')).toBeVisible()
  expect(backend.sent.at(-1)!.body.messages).toEqual([{ role: 'user', content: `Who is ${VALUES[0]}?` }])
  expect(await within(happened()).findByText(/with nothing redacted/)).toBeVisible()
  expect(await within(happened()).findByText('None')).toBeVisible()
})

test('late download: the alert has no source until the held log is delivered', async () => {
  backend.link = PROBABLE
  const user = await openScenario('The download is reported late')
  await press(user, 'Upload the file', 'Download, hold the log back')
  expect(within(happened()).getByText(/holding this log back/)).toBeVisible()
  expect(backend.sent[1]!.body.hold).toBe(true)

  await press(user, 'Send the prompt')
  expect(await within(happened()).findByText('No known source')).toBeVisible()
  expect(within(happened()).getByText(/the download log has not arrived/)).toBeVisible()

  await press(user, 'Deliver the late download log')
  expect(await within(happened()).findByText(/checked again/)).toBeVisible()
  expect(await within(happened()).findByText('Correct: linked, as expected.')).toBeVisible()
  expect(within(happened()).getByText(/^prod-data.play-.*customers\.csv$/)).toBeVisible()
  expect(backend.sent.at(-1)!.path).toBe(`/sim/held/${encodeURIComponent('s3:2')}/release`)
})

test('a held log that the simulator lost asks for a restart', async () => {
  const user = await openScenario('The download is reported late')
  await press(user, 'Upload the file', 'Download, hold the log back', 'Send the prompt')
  await waitFor(async () => expect(await button('Deliver the late download log')).toBeEnabled())
  backend.failNext = HttpResponse.json({ error: 'this log is not being held back' }, { status: 404 })
  await press(user, 'Deliver the late download log')
  expect(await screen.findByRole('alert')).toHaveTextContent('Restart the scenario')
})

test('a double click sends once', async () => {
  const { user } = openApp('/playground')
  const upload = await button('Upload the file')
  await user.dblClick(upload)
  expect(await within(happened()).findByText('500 PANs')).toBeVisible()
  expect(backend.sent).toHaveLength(1)
  // Even if the second click comes before React has disabled the button.
  await waitFor(async () => expect(await button('Copy to team-data')).toBeEnabled())
  const copy = await button('Copy to team-data')
  copy.click()
  copy.click()
  await waitFor(async () => expect(await button('Copy to public-site')).toBeEnabled())
  expect(backend.sent).toHaveLength(2)
})

test('a failed action explains itself and can be tried again', async () => {
  const { user } = openApp('/playground')
  backend.failNext = HttpResponse.error()
  await press(user, 'Upload the file')
  expect(await screen.findByRole('alert')).toHaveTextContent('No answer came back, so it may or may not have been done.')
  await press(user, 'Upload the file')
  expect(await within(happened()).findByText('500 PANs')).toBeVisible()
  expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  expect(backend.sent).toHaveLength(2)
})

test('a prompt the gateway could not record is not a finished step', async () => {
  const user = await openScenario('Paste into an AI prompt')
  await press(user, 'Upload the file', 'Download the file')
  await waitFor(async () => expect(await button('Send the prompt')).toBeEnabled())
  backend.failNext = HttpResponse.json({ error: { message: 'the request could not be recorded, so it was not sent' } }, { status: 503 })
  await press(user, 'Send the prompt')
  expect(await screen.findByRole('alert')).toHaveTextContent('The gateway did not do this. The request could not be recorded, so it was not sent.')
  await press(user, 'Send the prompt')
  expect(await within(happened()).findByText('Blocked')).toBeVisible()
})

test('a slow backend is explained after 20 seconds, and the step still completes later', async () => {
  vi.useFakeTimers({ toFake: ['Date'] })
  try {
    backend.storing = false
    const { user } = openApp('/playground')
    await press(user, 'Upload the file')
    expect(await within(happened()).findByText(/Not stored yet/)).toBeVisible()
    expect(within(happened()).queryByText(/still waiting in Kafka/)).not.toBeInTheDocument()
    vi.setSystemTime(Date.now() + 21_000)
    expect(await within(happened()).findByText(/still waiting in Kafka or the processor is down/)).toBeVisible()
    backend.storing = true
    expect(await within(happened()).findByText('500 PANs', {}, { timeout: 3000 })).toBeVisible()
    expect(within(happened()).getByText(/seen 21\.\d s later|seen 2[12]\.\d s later/)).toBeVisible()
  } finally {
    vi.useRealTimers()
  }
})

test('an outage of the processor API is shown, and polling survives it', async () => {
  onGet('/api/events/:id', {}, 503)
  const { user } = openApp('/playground')
  await press(user, 'Upload the file')
  expect(await within(happened()).findByText('The processor API is not answering.')).toBeVisible()
  onGet('/api/events/:id', { ...uploadEvent, artifact_id: null })
  expect(await within(happened()).findByText(/Stored as “Uploaded”/, {}, { timeout: 3000 })).toBeVisible()
})

test('switching scenarios keeps progress; restart begins again in a new folder', async () => {
  const { user } = openApp('/playground')
  await press(user, 'Upload the file', 'Copy to team-data')
  await user.click(await button('Paste into an AI prompt'))
  expect(await button('Upload the file')).toBeEnabled()
  await user.click(await button('Copy to a public bucket'))
  await waitFor(async () => expect(await button('Copy to public-site')).toBeEnabled())

  await press(user, 'Restart', 'Upload the file')
  await waitFor(() => expect(backend.sent).toHaveLength(3))
  expect(backend.sent[2]!.path).toBe('/sim/uploads')
  expect(backend.sent[2]!.body.key).not.toBe(backend.sent[0]!.body.key)
})

test('a link by another method than predicted is a wrong prediction', async () => {
  backend.link = PROBABLE
  const user = await openScenario('Edit on a laptop, then upload')
  await press(user, 'Upload the file', 'Download the file', 'Edit the file')
  move(/Rows kept/, 100)
  move(/New rows added/, 0)
  await press(user, 'Upload report.csv')
  expect(await within(happened()).findByText(/Wrong: we expected a link by “Same content”/)).toBeVisible()
})

test('the controls are locked while sending, and the prediction made at that moment is the one compared', async () => {
  backend.link = { method: 'SIMILAR_CONTENT', confidence: 'PROBABLE' }
  const user = await openScenario('Edit on a laptop, then upload')
  await press(user, 'Upload the file', 'Download the file', 'Edit the file')
  await button('Upload report.csv')
  let answer = () => {}
  backend.answering = new Promise<void>((resolve) => { answer = resolve })
  await press(user, 'Upload report.csv')
  expect(screen.getByRole('slider', { name: /New rows added/ })).toBeDisabled()
  move(/New rows added/, 200) // a browser would not allow this; it must not matter either
  answer()
  expect(await within(happened()).findByText('Correct: linked, as expected.')).toBeVisible()
})

test('moving the slider replaces an edited prompt', async () => {
  const user = await openScenario('Paste into an AI prompt')
  await press(user, 'Upload the file', 'Download the file')
  const text = await screen.findByRole('textbox', { name: /Prompt/ })
  await user.type(text, ' my own words')
  expect(text).toHaveDisplayValue(/my own words/)
  move(/PANs pasted/, 2)
  expect(text).toHaveValue(`Summarise these customers: ${VALUES[0]}, ${VALUES[1]}`)
})

test('the decision is predicted from the real policies and compared with the real decision', async () => {
  const [blocking] = policies as [Policy]
  backend.policies = [{ ...blocking, action: 'REDACT', min_count: 30 }]
  const user = await openScenario('Paste into an AI prompt')
  await press(user, 'Upload the file', 'Download the file')
  await waitFor(() => expect(prediction()).toHaveTextContent('Should be sent with the PANs redacted. It has 40 PANs.'))
  move(/PANs pasted/, 29)
  expect(prediction()).toHaveTextContent('Should be allowed, and sent unredacted.')
  backend.policies = [{ ...blocking, action: 'REDACT', min_count: 5 }] // changed behind our back
  await press(user, 'Send the prompt')
  expect(await within(happened()).findByText('Wrong: we expected “Allowed”, but it was “Redacted”.')).toBeVisible()
  expect(within(happened()).getByText(/with the sensitive values redacted/)).toBeVisible()
})

test('while the processor is still linking, no source is not reported as the answer', async () => {
  backend.linking = true
  const { user } = openApp('/playground')
  await press(user, 'Upload the file', 'Copy to team-data')
  expect(await within(happened()).findByText('Looking for the source…')).toBeVisible()
  expect(within(happened()).queryByText('No known source')).not.toBeInTheDocument()

  backend.linking = false
  expect(await within(happened()).findByText(/confidence certain/)).toBeVisible()
})

test('a file that could not be scanned has no final answers yet', async () => {
  const user = await openScenario('Edit on a laptop, then upload')
  await press(user, 'Upload the file', 'Download the file', 'Edit the file')
  await button('Upload report.csv')
  backend.scanStatus = 'FAILED'
  await press(user, 'Upload report.csv')
  expect(await within(happened()).findAllByText('Not known until the scan works')).toHaveLength(3) // source, prediction, alert
  expect(happened()).not.toHaveTextContent(/No known source|Wrong|None/)
})

test('after the late log is delivered, no old answer is shown, and the download itself is no longer held back', async () => {
  backend.link = PROBABLE
  const user = await openScenario('The download is reported late')
  await press(user, 'Upload the file', 'Download, hold the log back', 'Send the prompt')
  expect(await within(happened()).findByText('No known source')).toBeVisible()

  let answer = () => {}
  backend.lineageAnswering = new Promise<void>((resolve) => { answer = resolve })
  await press(user, 'Deliver the late download log')
  expect(await within(happened()).findByText(/checked again/)).toBeVisible()
  expect(happened()).not.toHaveTextContent(/No known source|Wrong/)
  // The prompt step shows the same facts, so it must wait for new ones as well.
  await user.click(screen.getByRole('button', { name: /Yash pastes values/ }))
  expect(happened()).not.toHaveTextContent(/No known source|Wrong/)
  answer()
  expect(await within(happened()).findByText('Correct: linked, as expected.')).toBeVisible()

  await user.click(await screen.findByRole('button', { name: /but the log is late ?Stored/ }))
  expect(within(happened()).getByText(/Stored as “Downloaded”/)).toBeVisible()
  expect(within(happened()).getByText(/held this log back, and delivered it later/)).toBeVisible()
  expect(happened()).not.toHaveTextContent('Nothing has arrived')
})

test('a gateway timeout does not claim that nothing was sent', async () => {
  const user = await openScenario('Paste into an AI prompt')
  await press(user, 'Upload the file', 'Download the file')
  await waitFor(async () => expect(await button('Send the prompt')).toBeEnabled())
  backend.failNext = new HttpResponse('<h1>Gateway timeout</h1>', { status: 504 })
  await press(user, 'Send the prompt')
  expect(await screen.findByRole('alert')).toHaveTextContent('No answer came back, so it may or may not have been done.')
  expect(await button('Send the prompt')).toHaveFocus() // ready to try again
})

test('a new step brings the view back to the latest step', async () => {
  const { user } = openApp('/playground')
  await press(user, 'Upload the file', 'Copy to team-data')
  await user.click(screen.getByRole('button', { name: /Xena uploads customers.csv/ }))
  await press(user, 'Copy to public-site')
  expect(await within(happened()).findByRole('heading', { name: /What happened: Rahul copies that to public-site/ })).toBeVisible()
})

test('keyboard focus follows the action, and is not taken when the page opens', async () => {
  const { user } = openApp('/playground')
  expect(document.body).toHaveFocus()
  await press(user, 'Upload the file')
  await waitFor(() => expect(within(happened()).getByRole('heading', { name: /What happened/ })).toHaveFocus())
  await press(user, 'Restart')
  expect(await button('Restart')).toHaveFocus()
})
