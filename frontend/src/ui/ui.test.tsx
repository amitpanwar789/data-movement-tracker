import { render, screen } from '@testing-library/react'
import { expect, test } from 'vitest'
import { policies } from '../test/data'
import { findingText, policyText } from './text'
import { Findings, Loaded } from './ui'

test('describes findings and policies in plain language', () => {
  expect(findingText({ data_type: 'IN_PAN', distinct_count: 1 })).toBe('1 PAN')
  expect(findingText({ data_type: 'AADHAAR', distinct_count: 1200 })).toBe('1,200 Aadhaar numbers')
  expect(policies.map(policyText)).toEqual([
    'Blocks a prompt with 5 or more PANs',
    'Alerts on a file in a public bucket with 1 or more Aadhaar numbers, card numbers or PANs',
  ])
  render(<Findings findings={[]} />)
  expect(screen.getByText('Nothing sensitive')).toBeVisible()
})

const show = (data: string | undefined, error: Error | null) =>
  render(<Loaded query={{ data, error, errorUpdateCount: error ? 1 : 0 }}>{(text) => <p>{text}</p>}</Loaded>)

test('shows loading, then failure when there is no data', () => {
  const { unmount } = show(undefined, null)
  expect(screen.getByRole('status')).toHaveTextContent('Loading')
  unmount()
  show(undefined, new Error('boom'))
  expect(screen.getByRole('alert')).toHaveTextContent('Could not load')
})

test('keeps the last data on screen, with a warning, when a refresh fails', () => {
  show('old rows', new Error('boom'))
  expect(screen.getByRole('alert')).toHaveTextContent('last data received')
  expect(screen.getByText('old rows')).toBeVisible()
})
