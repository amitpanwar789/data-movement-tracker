import { screen, waitFor } from '@testing-library/react'
import { beforeEach, expect, test } from 'vitest'
import type { AlertDetail } from '../api/types'
import { copyAlert, copyAlertDetail, copyEvent, customers, policies, prompt, promptAlert, promptAlertDetail, promptEvent, publicCopy } from '../test/data'
import { openApp } from '../test/render'
import { onGet } from '../test/server'

const AFTER_A_POLL = { timeout: 4000 }
const promptAddress = `/alerts/${promptAlert.id}`

beforeEach(() => {
  onGet('/api/policies', policies)
  onGet('/api/alerts/:id', (url) => (url.pathname.endsWith(copyAlert.id) ? copyAlertDetail : promptAlertDetail))
  onGet('/api/artifacts/:id', (url) => [customers, publicCopy, prompt].find(({ id }) => url.pathname.endsWith(id))!)
  onGet('/api/events/:id', promptEvent)
})

test('explains a blocked prompt and where its data came from', async () => {
  openApp(promptAddress)
  expect(await screen.findByRole('heading', { level: 1, name: 'Sensitive data in an AI prompt' })).toBeVisible()
  expect(await screen.findByText('Blocks a prompt with 5 or more PANs')).toBeVisible()
  expect(screen.getByText('The prompt was not sent to the AI provider.')).toBeVisible()
  expect(await screen.findByText('40 PANs')).toBeVisible()
  expect(await screen.findByText('Summarise these customers: [IN_PAN]')).toBeVisible()
  expect(screen.getByRole('button', { name: /prod-data.*customers\.csv/, pressed: false })).toBeVisible()
  expect(screen.queryByText(/No source is known/)).not.toBeInTheDocument()
})

test('explains a public file, which has no prompt text', async () => {
  const eventCalls = onGet('/api/events/:id', {}, 404)
  openApp(`/alerts/${copyAlert.id}`)
  expect(await screen.findByRole('heading', { level: 1, name: 'Sensitive data in a public bucket' })).toBeVisible()
  expect(screen.getByText(/Nothing was stopped/)).toBeVisible()
  expect(await screen.findByText('500 PANs')).toBeVisible()
  expect(screen.getByRole('link', { name: 'public-site/data.csv' })).toHaveAttribute('href', `/files/${publicCopy.id}`)
  expect(screen.queryByRole('heading', { name: 'Prompt text' })).not.toBeInTheDocument()
  expect(eventCalls).toHaveLength(0)
})

test('shows the id of a policy that was removed', async () => {
  onGet('/api/policies', [])
  openApp(promptAddress)
  expect(await screen.findByText(/no longer in the policy file/)).toBeVisible()
  expect(screen.getByText('pan-in-prompt')).toBeVisible()
})

test('a link appears by itself when the download is reported late', async () => {
  const early: AlertDetail = { ...promptAlertDetail, lineage: { artifact_id: prompt.id, pending: false, nodes: [promptAlertDetail.lineage.nodes[1]!], edges: [] } }
  let answer = early
  onGet('/api/alerts/:id', () => answer)
  openApp(promptAddress)
  expect(await screen.findByText(/No source is known yet/)).toBeVisible()

  answer = promptAlertDetail
  expect(await screen.findByRole('button', { name: /^Matching values, Probable/, pressed: true }, AFTER_A_POLL)).toBeVisible()
  expect(screen.queryByText(/No source is known yet/)).not.toBeInTheDocument()
})

test('does not say that there is no source while the processor is still looking', async () => {
  onGet('/api/alerts/:id', { ...promptAlertDetail, lineage: { ...promptAlertDetail.lineage, pending: true, nodes: [promptAlertDetail.lineage.nodes[1]!], edges: [] } })
  openApp(promptAddress)
  expect(await screen.findByText(/Looking for the source/)).toBeVisible()
  expect(screen.queryByText(/No source is known/)).not.toBeInTheDocument()
})

test('a copy names its source even if that file is not stored', async () => {
  onGet('/api/alerts/:id', { ...copyAlertDetail, lineage: { ...copyAlertDetail.lineage, nodes: [copyAlertDetail.lineage.nodes[1]!], edges: [] } })
  onGet('/api/events/:id', copyEvent)
  openApp(`/alerts/${copyAlert.id}`)
  expect(await screen.findByText(/This is a copy of prod-data\/customers\.csv\. That file is not stored here/)).toBeVisible()
  expect(screen.queryByText(/No source is known/)).not.toBeInTheDocument()
})

test('keeps the alert on screen, with a warning, while the backend is down', async () => {
  openApp(promptAddress)
  await screen.findByText('40 PANs')
  onGet('/api/alerts/:id', {}, 503)
  expect((await screen.findAllByText(/last data received/, {}, AFTER_A_POLL))[0]).toBeVisible()
  expect(screen.getByRole('heading', { level: 1, name: 'Sensitive data in an AI prompt' })).toBeVisible()

  onGet('/api/alerts/:id', promptAlertDetail)
  await waitFor(() => expect(screen.queryByText(/last data received/)).not.toBeInTheDocument(), AFTER_A_POLL)
})

test.each([
  [404, /no alert with this id/],
  [400, /does not contain a valid alert id/],
])('explains a %i answer and offers a way back', async (status, message) => {
  onGet('/api/alerts/:id', {}, status)
  openApp('/alerts/some-id')
  expect(await screen.findByText(message)).toBeVisible()
  expect(screen.getByRole('link', { name: 'Go to alerts' })).toHaveAttribute('href', '/alerts')
})

test('a failing backend is not reported as a missing alert', async () => {
  onGet('/api/alerts/:id', {}, 503)
  openApp(promptAddress)
  expect(await screen.findByRole('alert')).toHaveTextContent('Could not load')
})
