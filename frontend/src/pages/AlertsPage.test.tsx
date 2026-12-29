import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, useLocation, useNavigate } from 'react-router'
import { beforeEach, expect, test } from 'vitest'
import { App } from '../App'
import { Providers } from '../Providers'
import { copyAlert, policies, promptAlert, promptAlertDetail } from '../test/data'
import { openApp } from '../test/render'
import { onGet } from '../test/server'

let alertCalls: URL[]
const lastQuery = () => alertCalls.at(-1)!.searchParams

beforeEach(() => {
  onGet('/api/policies', policies)
  onGet('/api/people', ['rahul', 'xena', 'yash'])
  alertCalls = onGet('/api/alerts', (url) => {
    const severity = url.searchParams.get('severity')
    const person = url.searchParams.get('person')
    return [promptAlert, copyAlert].filter((alert) => (!severity || alert.severity === severity) && (!person || alert.person_id === person))
  })
})

test('describes each alert in plain words, in the order of the server', async () => {
  openApp('/alerts')
  await screen.findByText('Blocks a prompt with 5 or more PANs')
  const [, first, second] = screen.getAllByRole('row')
  for (const text of ['High', 'Sensitive data in an AI prompt', 'AI prompt', 'yash', 'Blocked']) expect(within(first!).getByText(text)).toBeVisible()
  for (const text of ['Critical', 'Sensitive data in a public bucket', 'public-site/data.csv', 'rahul', 'Alert only']) expect(within(second!).getByText(text)).toBeVisible()
  expect(screen.queryByText(/Only the latest/)).not.toBeInTheDocument()
})

test('shows the policy id when the policy is no longer in the file', async () => {
  onGet('/api/policies', [])
  openApp('/alerts')
  expect(await screen.findByText('Policy pan-in-prompt')).toBeVisible()
})

test('sends the filters to the server and drops a cleared one', async () => {
  const { user } = openApp('/alerts')
  await user.selectOptions(await screen.findByLabelText('Severity'), 'High')
  await screen.findByRole('option', { name: 'yash' })
  await user.selectOptions(screen.getByLabelText('Person'), 'yash')
  await waitFor(() => expect(screen.queryByText('rahul', { selector: 'td' })).not.toBeInTheDocument())
  expect(lastQuery().get('severity')).toBe('HIGH')
  expect(lastQuery().get('person')).toBe('yash')

  await user.selectOptions(screen.getByLabelText('Severity'), 'Any severity')
  expect(await screen.findByText('yash', { selector: 'td' })).toBeVisible()
  await waitFor(() => expect(lastQuery().has('severity')).toBe(false))
  expect(lastQuery().get('person')).toBe('yash')
})

/** Stands in for the browser's address bar and Back button. */
function Browser() {
  const { pathname, search } = useLocation()
  const navigate = useNavigate()
  return <button onClick={() => navigate(-1)}>Back from {pathname + search}</button>
}

test('the address keeps the filters, so Back restores them', async () => {
  onGet('/api/alerts/:id', {}, 404)
  const user = userEvent.setup()
  render(<Providers retry={false}><MemoryRouter initialEntries={['/alerts']}><App /><Browser /></MemoryRouter></Providers>)
  await user.selectOptions(await screen.findByLabelText('Severity'), 'High')
  expect(screen.getByRole('button', { name: 'Back from /alerts?severity=HIGH' })).toBeVisible()

  await user.click(await screen.findByRole('link', { name: 'Sensitive data in an AI prompt' }))
  await screen.findByRole('heading', { name: 'Alert not found' })
  await user.click(screen.getByRole('button', { name: /^Back from/ }))
  expect(screen.getByLabelText('Severity')).toHaveDisplayValue('High')
  await waitFor(() => expect(screen.queryByText('rahul', { selector: 'td' })).not.toBeInTheDocument())
})

test('takes the filters from the address and ignores a severity that does not exist', async () => {
  const { unmount } = openApp('/alerts?severity=HIGH&person=former-employee')
  expect(await screen.findByText(/No alerts match/)).toBeVisible()
  expect(screen.getByLabelText('Severity')).toHaveDisplayValue('High')
  expect(screen.getByLabelText('Person')).toHaveDisplayValue('former-employee')
  expect(lastQuery().get('person')).toBe('former-employee')
  unmount()

  openApp('/alerts?severity=EXTREME')
  expect(await screen.findByText('rahul', { selector: 'td' })).toBeVisible()
  expect(lastQuery().has('severity')).toBe(false)
})

test('tells "none match" apart from "none yet"', async () => {
  const { user } = openApp('/alerts?severity=LOW')
  await user.click(await screen.findByRole('link', { name: 'Show all alerts' }))
  expect(await screen.findByText('public-site/data.csv')).toBeVisible()

  onGet('/api/alerts', [])
  expect(await screen.findByText(/No alerts yet/, {}, { timeout: 4000 })).toBeVisible()
  expect(within(screen.getByRole('main')).getByRole('link', { name: 'Playground' })).toHaveAttribute('href', '/playground')
})

test('opens an alert with the keyboard', async () => {
  onGet('/api/alerts/:id', promptAlertDetail)
  onGet('/api/artifacts/:id', {}, 503)
  onGet('/api/events/:id', {}, 503)
  const { user } = openApp('/alerts?person=yash')
  const link = await screen.findByRole('link', { name: 'Sensitive data in an AI prompt' })
  expect(link).toHaveAttribute('href', `/alerts/${promptAlert.id}`)
  link.focus()
  await user.keyboard('{Enter}')
  expect(await screen.findByRole('heading', { level: 1, name: 'Sensitive data in an AI prompt' })).toBeVisible()
})

test('says so when the list is cut at the limit', async () => {
  onGet('/api/alerts', Array.from({ length: 200 }, (_, i) => ({ ...promptAlert, id: `alert-${i}` })))
  openApp('/alerts')
  expect(await screen.findByText(/Only the latest 200 alerts are shown/)).toBeVisible()
})
