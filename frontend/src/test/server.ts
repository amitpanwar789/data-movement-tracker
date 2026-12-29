import { http, HttpResponse, type JsonBodyType } from 'msw'
import { setupServer } from 'msw/node'

/** Answers fetch calls inside tests, so components run their real request code. */
export const server = setupServer()

/**
 * Prepares the answer to GET `path`. Pass a function to answer by query parameter or to change the
 * answer between calls. Returns the URLs requested so far.
 */
export function onGet(path: string, answer: JsonBodyType | ((url: URL) => JsonBodyType), status = 200): URL[] {
  const calls: URL[] = []
  server.use(
    http.get(path, ({ request }) => {
      const url = new URL(request.url)
      calls.push(url)
      return HttpResponse.json(typeof answer === 'function' ? answer(url) : answer, { status })
    }),
  )
  return calls
}
