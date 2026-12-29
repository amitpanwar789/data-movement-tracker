import { http, HttpResponse } from 'msw'
import { expect, test } from 'vitest'
import { onGet, server } from '../test/server'
import { uploadEvent } from '../test/data'
import { request, withQuery } from './http'
import { fetchEvent } from './processor'
import { sendPrompt, simulator } from './simulator'

test('leaves unset filters out of the address and encodes the others', () => {
  expect(withQuery('/api/files', { q: 'a&b', sensitive: false, person: undefined, limit: 5 })).toBe('/api/files?q=a%26b&limit=5')
  expect(withQuery('/api/files', { q: '' })).toBe('/api/files')
})

test('an event that is not stored yet is null, but an outage is an error', async () => {
  onGet('/api/events/:id', {}, 404)
  expect(await fetchEvent('s3:up')).toBeNull()
  onGet('/api/events/:id', {}, 503)
  await expect(fetchEvent('s3:up')).rejects.toMatchObject({ status: 503 })
  onGet('/api/events/:id', uploadEvent)
  expect(await fetchEvent('s3:up')).toEqual(uploadEvent)
})

test('survives an error page that is not JSON', async () => {
  server.use(http.get('/api/people', () => new HttpResponse('<h1>Bad gateway</h1>', { status: 502 })))
  await expect(request('/api/people')).rejects.toMatchObject({ status: 502, message: 'The server answered 502' })
})

test('shows the reason the simulator gives', async () => {
  server.use(http.post('/sim/copies', () => HttpResponse.json({ error: 'the source file does not exist' }, { status: 404 })))
  const file = { bucket: 'prod-data', key: 'play-a/x.csv' } as const
  await expect(simulator.copy('yash', file, file)).rejects.toThrow('the source file does not exist')
})

const gateway = (body: object, status: number, headers = {}) =>
  server.use(http.post('/gateway/v1/chat/completions', () => HttpResponse.json(body, { status, headers })))

test('tells an answered, a blocked and a failed prompt apart', async () => {
  gateway({ choices: [{ message: { content: 'Hi' } }] }, 200, { 'X-Event-Id': 'ai:1' })
  expect(await sendPrompt('yash', 'x')).toEqual({ outcome: 'answered', reply: 'Hi', eventId: 'ai:1' })
  gateway({ error: { policy_id: 'pan-in-prompt', message: 'blocked' } }, 403, { 'X-Event-Id': 'ai:2' })
  expect(await sendPrompt('yash', 'x')).toEqual({ outcome: 'blocked', policyId: 'pan-in-prompt', message: 'blocked', eventId: 'ai:2' })
  gateway({ error: { message: 'not recorded' } }, 503)
  expect(await sendPrompt('yash', 'x')).toEqual({ outcome: 'failed', status: 503, message: 'not recorded', eventId: null })
})
