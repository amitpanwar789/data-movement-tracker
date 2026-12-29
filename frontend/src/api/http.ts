export class HttpError extends Error {
  readonly status: number
  readonly body: unknown

  constructor(status: number, body: unknown) {
    super(messageFrom(body) ?? `The server answered ${status}`)
    this.status = status
    this.body = body
  }
}

export type Query = Record<string, string | number | boolean | undefined>

/** Leaves out empty values, so an unset filter is not sent at all. */
export function withQuery(path: string, query: Query): string {
  const params = new URLSearchParams()
  for (const [name, value] of Object.entries(query)) {
    if (value !== undefined && value !== '' && value !== false) params.set(name, String(value))
  }
  const text = params.toString()
  return text ? `${path}?${text}` : path
}

export async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(path, init)
  const text = await response.text()
  let body: unknown = text
  try {
    body = JSON.parse(text)
  } catch {
    // An error page from a proxy is not JSON. Keep the text.
    if (response.ok) throw new HttpError(response.status, 'The answer was not JSON')
  }
  if (!response.ok) throw new HttpError(response.status, body)
  return body as T
}

export function postJson<T>(path: string, body: unknown): Promise<T> {
  return request<T>(path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  })
}

/** The simulator answers {"error": "<sentence>"}. */
function messageFrom(body: unknown): string | undefined {
  const error = (body as { error?: unknown } | null)?.error
  return typeof error === 'string' && error !== '' && error.includes(' ') ? error : undefined
}
