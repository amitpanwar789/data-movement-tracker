import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { BrowserRouter } from 'react-router'
import { beforeEach, expect, test } from 'vitest'
import type { TrackedEvent } from '../api/types'
import { App } from '../App'
import { Providers } from '../Providers'
import { copyEvent, promptAlert, promptEvent, publicCopy, readEvent, uploadEvent } from '../test/data'
import { openApp } from '../test/render'
import { onGet } from '../test/server'

const AFTER_A_POLL = { timeout: 4000 } // the screen asks again every 2 seconds
const deleteEvent: TrackedEvent = {
  ...uploadEvent, event_id: 's3:delete', action: 'OBJECT_DELETED', artifact_id: null, payload: { ...uploadEvent.payload, action: 'OBJECT_DELETED' },
}
const row = (sentence: string | RegExp) => screen.findByRole('button', { name: sentence })

beforeEach(() => {
  onGet('/api/people', ['rahul', 'xena', 'yash'])
})

test('tells each action as a sentence, in the order the server gives', async () => {
  onGet('/api/events', [promptEvent, copyEvent, readEvent, deleteEvent, uploadEvent])
  openApp('/activity')
  await row(/Yash sent an AI prompt/)
  const sentences = screen.getAllByRole('listitem').map((item) => item.textContent)
  expect(sentences).toEqual([
    expect.stringContaining('Yash sent an AI prompt with 40 PANs: blocked'),
    expect.stringContaining('Rahul copied prod-data/customers.csv to public-site/data.csv'),
    expect.stringContaining('Yash downloaded prod-data/customers.csv'),
    expect.stringContaining('Xena deleted prod-data/customers.csv'),
    expect.stringContaining('Xena uploaded prod-data/customers.csv'),
  ])
})

test('describes a harmless prompt, and keeps an unknown identity as it is', async () => {
  const payload = { ...promptEvent.payload, prompt: { ...promptEvent.payload.prompt!, findings: [], decision: 'ALLOW' as const, policy_id: null } }
  onGet('/api/events', [{ ...promptEvent, person_id: 'gwkey:new-laptop', payload }])
  openApp('/activity')
  expect(await row(/gwkey:new-laptop sent an AI prompt with nothing sensitive: allowed/)).toBeVisible()
})

test.each([
  ['2027-01-04T10:01:00Z', null],
  ['2027-01-04T10:12:00Z', 'arrived 12 min later'],
  ['2027-01-04T13:05:00Z', 'arrived 3 hours later'],
  ['2027-01-07T10:00:00Z', 'arrived 3 days later'],
])('an event of 10:00 that arrived at %s says: %s', async (received_at, text) => {
  onGet('/api/events', [{ ...uploadEvent, received_at }])
  openApp('/activity')
  const shown = await row(/Xena uploaded/)
  if (text) expect(shown).toHaveTextContent(text)
  else expect(shown).not.toHaveTextContent('later')
})

test('filters are sent to the server and kept in the address', async () => {
  const calls = onGet('/api/events', (url) => (url.searchParams.get('person') === 'yash' ? [readEvent] : [copyEvent, readEvent]))
  window.history.replaceState(null, '', '/activity')
  render(<Providers retry={false}><BrowserRouter><App /></BrowserRouter></Providers>)
  const user = userEvent.setup()
  await row(/Rahul copied/)

  await user.selectOptions(screen.getByLabelText('Person'), 'yash')
  await waitFor(() => expect(screen.queryByRole('button', { name: /Rahul copied/ })).not.toBeInTheDocument())
  await user.selectOptions(screen.getByLabelText('Action'), 'Downloaded')
  await waitFor(() => expect(calls.at(-1)!.search).toBe('?limit=200&person=yash&action=OBJECT_READ'))
  expect(window.location.search).toBe('?person=yash&action=OBJECT_READ')

  await user.selectOptions(screen.getByLabelText('Person'), 'Everyone')
  await waitFor(() => expect(window.location.search).toBe('?action=OBJECT_READ'))
})

test('reads the filters from the address, and ignores an action that does not exist', async () => {
  const calls = onGet('/api/events', [readEvent])
  openApp('/activity?person=someone-new&action=EXPLODED')
  await row(/Yash downloaded/)
  expect(calls[0]!.search).toBe('?limit=200&person=someone-new')
  expect(screen.getByLabelText('Person')).toHaveDisplayValue('someone-new')
  expect(screen.getByLabelText('Action')).toHaveDisplayValue('All actions')
})

test('a row opens to show the identity, the event and the file, and stays open when new rows arrive', async () => {
  let answer = [copyEvent]
  onGet('/api/events', () => answer)
  const { user } = openApp('/activity')
  const copied = await row(/Rahul copied/)
  expect(copied).toHaveAttribute('aria-expanded', 'false')
  await user.click(copied)

  expect(copied).toHaveAttribute('aria-expanded', 'true')
  const details = within(screen.getByRole('listitem'))
  expect(details.getByText('s3:copy')).toBeVisible()
  expect(details.getByText('Amazon S3, reported by CloudTrail')).toBeVisible()
  expect(details.getByText('arn:aws:iam::111122223333:user/rahul')).toBeVisible()
  expect(details.getByText('rahul')).toBeVisible()
  expect(details.getByText(/this identity belongs to rahul/)).toBeVisible()
  expect(JSON.parse(details.getByLabelText('Event as JSON').textContent!)).toEqual(copyEvent.payload)
  expect(details.getByRole('link', { name: /See this file/ })).toHaveAttribute('href', `/files/${publicCopy.id}`)

  answer = [promptEvent, copyEvent, uploadEvent]
  const arrived = await screen.findByRole('button', { name: /Yash sent an AI prompt/ }, AFTER_A_POLL)
  expect(copied).toHaveAttribute('aria-expanded', 'true')
  expect(screen.getByLabelText('Event as JSON')).toBeVisible()
  // Only the rows that arrived while watching are highlighted, wherever they land in the list.
  expect(arrived.closest('li')).toHaveClass('activity-new')
  expect(screen.getByRole('button', { name: /Xena uploaded/ }).closest('li')).toHaveClass('activity-new')
  expect(copied.closest('li')).not.toHaveClass('activity-new')

  await user.click(copied)
  expect(screen.queryByLabelText('Event as JSON')).not.toBeInTheDocument()
})

test('rows that appear because a filter changed are not marked as new', async () => {
  onGet('/api/events', (url) => (url.searchParams.has('person') ? [readEvent] : [copyEvent, readEvent]))
  const { user } = openApp('/activity?person=yash')
  await row(/Yash downloaded/)
  await user.selectOptions(screen.getByLabelText('Person'), 'Everyone')
  expect((await row(/Rahul copied/)).closest('li')).not.toHaveClass('activity-new')
})

test('a prompt links to its alert only when it raised one', async () => {
  const quiet = { ...promptEvent, event_id: 'ai:quiet', person_id: 'xena' }
  onGet('/api/events', [promptEvent, quiet])
  const calls = onGet('/api/alerts', (url) => (url.searchParams.get('event_id') === 'ai:prompt' ? [promptAlert] : []))
  const { user } = openApp('/activity')
  await user.click(await row(/Yash sent/))
  expect(await screen.findByRole('link', { name: /See the alert/ })).toHaveAttribute('href', `/alerts/${promptAlert.id}`)
  expect(screen.queryByRole('link', { name: /See this file/ })).not.toBeInTheDocument()

  await user.click(await row(/Xena sent/))
  await waitFor(() => expect(calls.some((url) => url.searchParams.get('event_id') === 'ai:quiet')).toBe(true))
  expect(screen.getAllByRole('link', { name: /See the alert/ })).toHaveLength(1)
})

test('a download has no file version of its own to link to, and says when an identity is unknown', async () => {
  onGet('/api/events', [{ ...readEvent, person_id: readEvent.payload.actor.raw_id }])
  const { user } = openApp('/activity')
  await user.click(await row(/downloaded/))
  expect(screen.getByText(/not listed in config\/identities.yaml/)).toBeVisible()
  expect(screen.queryByRole('link', { name: /See this file/ })).not.toBeInTheDocument()
})

test('tells "nothing yet" apart from "nothing matches"', async () => {
  onGet('/api/events', [])
  const { user } = openApp('/activity?person=yash')
  expect(await screen.findByText(/No events match these filters/)).toBeVisible()
  await user.click(screen.getByRole('button', { name: 'Clear filters' }))
  expect(await screen.findByText(/Nothing has happened yet/)).toBeVisible()
  expect(within(screen.getByRole('main')).getByRole('link', { name: 'Playground' })).toHaveAttribute('href', '/playground')
})

test('says so when only the latest events are shown', async () => {
  onGet('/api/events', Array.from({ length: 200 }, (_, n) => ({ ...uploadEvent, event_id: `s3:${n}` })))
  openApp('/activity')
  expect(await screen.findByText('Only the latest 200 events are shown.')).toBeVisible()
})

test('keeps the rows, with a warning, when the backend stops answering', async () => {
  onGet('/api/events', [copyEvent])
  openApp('/activity')
  await row(/Rahul copied/)
  onGet('/api/events', {}, 503)
  expect(await screen.findByRole('alert', {}, AFTER_A_POLL)).toHaveTextContent('last data received')
  expect(await row(/Rahul copied/)).toBeVisible()
})
