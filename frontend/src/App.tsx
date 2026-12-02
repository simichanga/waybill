import { useCallback, useEffect, useState, type ReactNode } from 'react'
import { ApiError, fetchMe, loginUrl, logout, type Me } from './api'
import { useLang, type Lang, type Strings } from './i18n'
import markUrl from './assets/waybill-mark.svg'

type State =
  | { kind: 'loading' }
  | { kind: 'signedOut' }
  | { kind: 'signedIn'; me: Me }
  | { kind: 'error'; rateLimited: boolean }

export default function App() {
  const [lang, t, setLang] = useLang()
  const [state, setState] = useState<State>({ kind: 'loading' })

  const load = useCallback(() => {
    fetchMe()
      .then((me) => setState(me ? { kind: 'signedIn', me } : { kind: 'signedOut' }))
      .catch((error) => setState({ kind: 'error', rateLimited: error instanceof ApiError && error.status === 429 }))
  }, [])

  useEffect(load, [load])

  const retry = () => {
    setState({ kind: 'loading' })
    load()
  }

  const languages = <LanguageSwitch lang={lang} t={t} onChange={setLang} />

  switch (state.kind) {
    case 'signedIn':
      return <SignedIn me={state.me} t={t} languages={languages} />
    case 'signedOut':
      return <SignedOut lang={lang} t={t} languages={languages} />
    case 'error':
      return (
        <Split t={t} languages={languages}>
          <p className="notice" role="alert">
            {state.rateLimited ? t.rateLimited : t.loadError}
          </p>
          <button type="button" className="button" onClick={retry}>
            {t.retry}
          </button>
        </Split>
      )
    case 'loading':
      return (
        <Split t={t} languages={languages}>
          <p className="muted" role="status">
            {t.loading}
          </p>
        </Split>
      )
  }
}

function SignedOut({ lang, t, languages }: { lang: Lang; t: Strings; languages: ReactNode }) {
  // Spring sends a failed login back to /?login_error.
  const loginFailed = new URLSearchParams(window.location.search).has('login_error')
  return (
    <Split t={t} languages={languages}>
      <div>
        <h1>{t.signInTitle}</h1>
        <p className="muted">{t.signInBody}</p>
      </div>
      {loginFailed && (
        <p className="notice" role="alert">
          {t.loginError}
        </p>
      )}
      <a className="button" href={loginUrl(lang)}>
        {t.signInButton}
      </a>
      <p className="muted small center">{t.newAccount}</p>
    </Split>
  )
}

function SignedIn({ me, t, languages }: { me: Me; t: Strings; languages: ReactNode }) {
  const claim = (name: string) => {
    const value = me.claims[name]
    return typeof value === 'string' ? value : undefined
  }
  const name = claim('name') ?? claim('email') ?? me.subject
  const verified = me.claims['email_verified'] === true

  return (
    <div className="app">
      <header className="topbar">
        <Logo />
        <div className="topbar-actions">
          {languages}
          <button type="button" className="button button-light" onClick={logout}>
            {t.signOut}
          </button>
        </div>
      </header>
      <main className="content">
        <h1>
          {t.welcome}, {claim('given_name') ?? name}
        </h1>
        <section className="card" aria-labelledby="account-title">
          <h2 id="account-title">{t.accountTitle}</h2>
          <dl>
            <dt>{t.name}</dt>
            <dd>{name}</dd>
            <dt>{t.email}</dt>
            <dd>{claim('email') ?? '-'}</dd>
            <dt>{t.emailVerified}</dt>
            <dd>{verified ? t.yes : t.no}</dd>
            <dt>{t.accountId}</dt>
            <dd className="mono">{me.subject}</dd>
          </dl>
        </section>
      </main>
      <Footer />
    </div>
  )
}

// Signed-out layout: the brand panel next to whatever the right side needs.
function Split({ t, languages, children }: { t: Strings; languages: ReactNode; children: ReactNode }) {
  return (
    <div className="split">
      <section className="brand">
        <Logo />
        <div className="pitch">
          <h2>{t.pitchTitle}</h2>
          <p>{t.pitchBody}</p>
        </div>
      </section>
      <main className="side">
        <div className="side-top">{languages}</div>
        <div className="side-center">
          <div className="stack">{children}</div>
        </div>
        <Footer />
      </main>
    </div>
  )
}

function LanguageSwitch({ lang, t, onChange }: { lang: Lang; t: Strings; onChange: (lang: Lang) => void }) {
  return (
    <nav className="languages" aria-label={t.language}>
      {(['ro', 'en'] as const).map((code) => (
        <button
          key={code}
          type="button"
          lang={code}
          aria-pressed={lang === code}
          onClick={() => onChange(code)}
        >
          {code.toUpperCase()}
        </button>
      ))}
    </nav>
  )
}

// The name is text, not part of the SVG, so it renders in the page's font.
function Logo() {
  return (
    <div className="logo">
      <img src={markUrl} alt="" />
      <span>Waybill</span>
    </div>
  )
}

function Footer() {
  return <footer className="footer">Waybill</footer>
}
