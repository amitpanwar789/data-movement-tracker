import { act, render, screen } from '@testing-library/react'
import { expect, test, vi } from 'vitest'
import { useAlert, usePeople } from './api/processor'
import { Providers } from './Providers'
import { onGet } from './test/server'
import { Loaded } from './ui/ui'

// These use the real retry settings, which the other tests turn off to be fast.
const People = () => <Loaded query={usePeople()}>{(people) => <p>{people.join()}</p>}</Loaded>
const Alert = () => <Loaded query={useAlert('x')}>{() => null}</Loaded>

test('an outage at the start is reported once, without going back to "Loading"', async () => {
  let status = 503
  const calls: number[] = []
  vi.spyOn(globalThis, 'fetch').mockImplementation(async () => {
    calls.push(status)
    return Response.json(['yash'], { status })
  })
  render(<Providers><People /></Providers>)
  await screen.findByRole('alert', {}, { timeout: 6000 })
  const failed = calls.length
  await vi.waitFor(() => {
    expect(screen.queryByText('Loading…')).not.toBeInTheDocument()
    expect(calls.length).toBeGreaterThan(failed) // the next attempt is under way
  }, { timeout: 4000, interval: 20 })
  expect(screen.getByRole('alert')).toBeVisible()
  status = 200
  expect(await screen.findByText('yash', {}, { timeout: 6000 })).toBeVisible()
}, 20_000)

test('a 404 is not tried again before it is shown', async () => {
  const calls = onGet('/api/alerts/:id', {}, 404)
  render(<Providers><Alert /></Providers>)
  await screen.findByRole('alert')
  expect(calls).toHaveLength(1)
})

test('polling goes on when the laptop loses its network, because the backend is local', async () => {
  const calls = onGet('/api/people', ['yash'])
  render(<Providers><People /></Providers>)
  await screen.findByText('yash')
  act(() => void window.dispatchEvent(new Event('offline')))
  await vi.waitFor(() => expect(calls.length).toBeGreaterThan(1), { timeout: 4000 })
  act(() => void window.dispatchEvent(new Event('online')))
})
