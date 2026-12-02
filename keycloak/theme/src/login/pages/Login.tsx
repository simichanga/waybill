import { useState } from 'react'
import { kcSanitize } from 'keycloakify/lib/kcSanitize'
import type { PageProps } from 'keycloakify/login/pages/PageProps'
import type { KcContext } from '../KcContext'
import type { I18n } from '../i18n'

// Email and password only: no username login, remember me, social or passkey
// options, since the realm turns none of them on. Keycloak's stock ids
// (#username, #password, #kc-login) are kept.
export default function Login(props: PageProps<Extract<KcContext, { pageId: 'login.ftl' }>, I18n>) {
  const { kcContext, i18n, doUseDefaultCss, Template, classes } = props
  const { realm, url, usernameHidden, login, auth, registrationDisabled, messagesPerField } = kcContext
  const { msg, msgStr } = i18n
  const [submitting, setSubmitting] = useState(false)

  const hasError = messagesPerField.existsError('username', 'password')
  const error = hasError && (
    <p
      id="input-error"
      className="field-error"
      aria-live="polite"
      dangerouslySetInnerHTML={{ __html: kcSanitize(messagesPerField.getFirstError('username', 'password')) }}
    />
  )

  return (
    <Template
      kcContext={kcContext}
      i18n={i18n}
      doUseDefaultCss={doUseDefaultCss}
      classes={classes}
      displayMessage={!hasError}
      headerNode={msg('signInTitle')}
      displayInfo={realm.registrationAllowed && !registrationDisabled}
      infoNode={
        <>
          {msg('noAccount')} <a href={url.registrationUrl}>{msg('toRegister')}</a>
        </>
      }
    >
      <p className="muted sub">{msg('signInSub')}</p>
      <form
        id="kc-form-login"
        className="form"
        action={url.loginAction}
        method="post"
        onSubmit={() => setSubmitting(true)}
      >
        <div className="fields">
          {!usernameHidden && (
            <div className="field">
              <label htmlFor="username">{msg('email')}</label>
              <input
                id="username"
                name="username"
                type="email"
                defaultValue={login.username ?? ''}
                placeholder={msgStr('emailPlaceholder')}
                autoComplete="username"
                autoFocus
                aria-invalid={hasError}
              />
              {error}
            </div>
          )}
          <div className="field">
            <div className="row">
              <label htmlFor="password">{msg('password')}</label>
              {realm.resetPasswordAllowed && (
                <a className="small" href={url.loginResetCredentialsUrl}>
                  {msg('doForgotPassword')}
                </a>
              )}
            </div>
            <input
              id="password"
              name="password"
              type="password"
              autoComplete="current-password"
              aria-invalid={hasError}
            />
            {usernameHidden && error}
          </div>
        </div>
        <input type="hidden" name="credentialId" value={auth.selectedCredential} />
        <button id="kc-login" name="login" type="submit" className="button" disabled={submitting}>
          {msg('signInButton')}
        </button>
      </form>
    </Template>
  )
}
