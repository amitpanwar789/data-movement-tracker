/** For setSearchParams: changes one filter in the address and keeps the others. An empty value removes it. */
export const withParam = (name: string, value: string) => (params: URLSearchParams) => {
  if (value) params.set(name, value)
  else params.delete(name)
  return params
}
