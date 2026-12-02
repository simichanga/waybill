// The SPA never sees a token. Every call rides on the SESSION cookie the BFF
// sets at login, and writes carry the CSRF token Spring left in XSRF-TOKEN.

export type Me = {
  subject: string
  issuer: string
  claims: Record<string, unknown>
}

// Full page navigation, not fetch: the login is a chain of redirects through
// Keycloak. The language goes along so Keycloak's pages open in it (ui_locales).
export const loginUrl = (lang: string) => `/oauth2/authorization/keycloak?lang=${lang}`

// The status travels with the error so a 429 (rate limited) can be told apart
// from the service being down.
export class ApiError extends Error {
  readonly status: number

  constructor(status: number) {
    super(`GET /api/v1/me answered ${status}`)
    this.status = status
  }
}

// 401 means no session (or an expired one). The API never redirects a browser
// to log in, so this is the one signal the SPA needs.
export async function fetchMe(): Promise<Me | null> {
  const response = await fetch('/api/v1/me', { headers: { Accept: 'application/json' } })
  if (response.status === 401) {
    return null
  }
  if (!response.ok) {
    throw new ApiError(response.status)
  }
  return response.json()
}

// Spring answers with a redirect to Keycloak's end-session endpoint, which
// redirects back to /. It's all one origin behind the proxy, so fetch follows
// the whole chain and Keycloak clears its SSO cookies on the way.
export async function logout(): Promise<void> {
  await fetch('/logout', { method: 'POST', headers: { 'X-XSRF-TOKEN': cookie('XSRF-TOKEN') ?? '' } })
  window.location.assign('/')
}

function cookie(name: string): string | undefined {
  return document.cookie
    .split('; ')
    .find((entry) => entry.startsWith(`${name}=`))
    ?.slice(name.length + 1)
}
