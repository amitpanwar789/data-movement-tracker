import { render } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter } from 'react-router'
import { App } from '../App'
import { Providers } from '../Providers'

/** Opens the whole app at an address, as a browser would. */
export function openApp(address: string) {
  const user = userEvent.setup()
  return { user, ...render(<Providers retry={false}><MemoryRouter initialEntries={[address]}><App /></MemoryRouter></Providers>) }
}
