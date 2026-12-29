import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { type ReactNode, useState } from 'react'
import { HttpError } from './api/http'

export function Providers({ children, retry = true }: { children: ReactNode; retry?: boolean }) {
  const [client] = useState(
    () =>
      new QueryClient({
        defaultOptions: {
          // The backend runs on this machine, so it can be reached without Wi-Fi. By default polling would stop silently.
          // Asking again will not fix a 4xx. The regular polling also recovers after an outage.
          queries: { networkMode: 'always', retry: (count, error) => retry && count < 2 && !(error instanceof HttpError && error.status < 500) },
        },
      }),
  )
  return <QueryClientProvider client={client}>{children}</QueryClientProvider>
}
