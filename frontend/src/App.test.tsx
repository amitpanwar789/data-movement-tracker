import { screen } from '@testing-library/react'
import { expect, test } from 'vitest'
import { openApp } from './test/render'
import { onGet } from './test/server'

test('an unknown address says so and offers a way back', () => {
  openApp('/nothing-here')
  expect(screen.getByRole('heading', { name: 'Page not found' })).toBeVisible()
  expect(document.title).toBe('Data Movement Tracker')
  expect(screen.getByRole('link', { name: 'Go to alerts' })).toHaveAttribute('href', '/alerts')
})

test('the browser tab names the screen', async () => {
  onGet('/api/files', [])
  openApp('/files')
  expect(await screen.findByText(/No files yet/)).toBeVisible()
  expect(document.title).toBe('Files - Data Movement Tracker')
})
