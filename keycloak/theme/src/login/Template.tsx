import { useEffect } from 'react'
import { kcSanitize } from 'keycloakify/lib/kcSanitize'
import type { TemplateProps } from 'keycloakify/login/TemplateProps'
import { useInitialize } from 'keycloakify/login/Template.useInitialize'
import type { I18n } from './i18n'
import type { KcContext } from './KcContext'
import markUrl from '../assets/waybill-mark.svg'

// Every Keycloak page in the SPA's signed-out layout (frontend/src/App.tsx,
// Split): brand panel, then the page on the right. Keycloakify's stock
// pages render their forms inside it with our class names (KcPage.tsx).
export default function Template(props: TemplateProps<KcContext, I18n>) {
  const {
    displayInfo = false,
    displayMessage = true,
    headerNode,
    socialProvidersNode = null,
    infoNode = null,
    documentTitle,
    kcContext,
    i18n,
    doUseDefaultCss,
    children,
  } = props
  const { msg, msgStr, currentLanguage, enabledLanguages } = i18n
  const { auth, url, message, isAppInitiatedAction } = kcContext

  useEffect(() => {
    document.title = documentTitle ?? 'Waybill'
    document.documentElement.lang = currentLanguage.languageTag
  }, [documentTitle, currentLanguage.languageTag])

  const { isReadyToRender } = useInitialize({ kcContext, doUseDefaultCss })
  if (!isReadyToRender) {
    return null
  }

  return (
    <div className="split">
      <section className="brand">
        <div className="logo">
          <img src={markUrl} alt="" />
          <span>Waybill</span>
        </div>
        <div className="pitch">
          <h2>{msg('pitchTitle')}</h2>
          <p>{msg('pitchBody')}</p>
        </div>
      </section>
      <main className="side">
        {enabledLanguages.length > 1 && (
          <nav className="languages side-top" aria-label={msgStr('language')}>
            {/* Keycloak lists them alphabetically; Romanian first, like the SPA. */}
            {enabledLanguages.toSorted((a) => (a.languageTag === 'ro' ? -1 : 1)).map(({ languageTag, href }) => (
              <a
                key={languageTag}
                href={href}
                lang={languageTag}
                aria-current={languageTag === currentLanguage.languageTag ? 'true' : undefined}
              >
                {languageTag.toUpperCase()}
              </a>
            ))}
          </nav>
        )}
        <div className="side-center">
          <div className="stack">
            {/* Mid-flow pages (reset, update password) show who is signing in, with a way to start over. */}
            {auth?.showUsername && !auth.showResetCredentials && (
              <p className="muted small">
                {auth.attemptedUsername} · <a href={url.loginRestartFlowUrl}>{msg('restartLoginTooltip')}</a>
              </p>
            )}
            <h1>{headerNode}</h1>
            {/* App-initiated actions shouldn't see warnings about completing the action. */}
            {displayMessage && message !== undefined && (message.type !== 'warning' || !isAppInitiatedAction) && (
              <p
                className={`notice notice-${message.type}`}
                role={message.type === 'error' ? 'alert' : 'status'}
                dangerouslySetInnerHTML={{ __html: kcSanitize(message.summary) }}
              />
            )}
            {children}
            {auth?.showTryAnotherWayLink && (
              <form id="kc-select-try-another-way-form" action={url.loginAction} method="post">
                <input type="hidden" name="tryAnotherWay" value="on" />
                <button type="submit" className="link">
                  {msg('doTryAnotherWay')}
                </button>
              </form>
            )}
            {socialProvidersNode}
            {displayInfo && <div className="alt">{infoNode}</div>}
          </div>
        </div>
        <footer className="footer">Waybill</footer>
      </main>
    </div>
  )
}
