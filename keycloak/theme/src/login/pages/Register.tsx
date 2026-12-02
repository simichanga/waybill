import { kcSanitize } from 'keycloakify/lib/kcSanitize'
import type { PageProps } from 'keycloakify/login/pages/PageProps'
import type { KcContext } from '../KcContext'
import type { I18n } from '../i18n'

type RegisterContext = Extract<KcContext, { pageId: 'register.ftl' }>

// Fixed fields instead of Keycloakify's user-profile renderer: the realm's
// profile is Keycloak's default (email as username, first and last name). A
// new profile attribute has to be added here too.
export default function Register(props: PageProps<RegisterContext, I18n>) {
  const { kcContext, i18n, doUseDefaultCss, Template, classes } = props
  const { url, messagesPerField, profile, passwordRequired } = kcContext
  const { msg, msgStr } = i18n

  const field = (name: string, label: string, type: string, autoComplete: string, placeholder?: string) => {
    const invalid = messagesPerField.existsError(name)
    return (
      <div className="field">
        <label htmlFor={name}>{label}</label>
        <input
          id={name}
          name={name}
          type={type}
          defaultValue={type === 'password' ? undefined : (profile.attributesByName[name]?.value ?? '')}
          placeholder={placeholder}
          autoComplete={autoComplete}
          aria-invalid={invalid}
          aria-describedby={invalid ? `${name}-error` : undefined}
        />
        {invalid && (
          <p
            id={`${name}-error`}
            className="field-error"
            aria-live="polite"
            dangerouslySetInnerHTML={{ __html: kcSanitize(messagesPerField.get(name)) }}
          />
        )}
      </div>
    )
  }

  return (
    <Template
      kcContext={kcContext}
      i18n={i18n}
      doUseDefaultCss={doUseDefaultCss}
      classes={classes}
      headerNode={msg('registerTitle')}
      displayMessage={messagesPerField.exists('global')}
      displayInfo
      infoNode={
        <>
          {msg('haveAccount')} <a href={url.loginUrl}>{msg('toSignIn')}</a>
        </>
      }
    >
      <p className="muted sub">{msg('registerSub')}</p>
      <form id="kc-register-form" className="form" action={url.registrationAction} method="post">
        <div className="fields">
          <div className="pair">
            {field('firstName', msgStr('firstName'), 'text', 'given-name')}
            {field('lastName', msgStr('lastName'), 'text', 'family-name')}
          </div>
          {field('email', msgStr('email'), 'email', 'email', msgStr('emailPlaceholder'))}
          {/* Keycloak leaves it out if the realm defers the password until the email is confirmed. */}
          {passwordRequired && (
            <>
              {field('password', msgStr('password'), 'password', 'new-password')}
              {field('password-confirm', msgStr('passwordConfirm'), 'password', 'new-password')}
            </>
          )}
        </div>
        <button type="submit" className="button">
          {msg('registerButton')}
        </button>
      </form>
    </Template>
  )
}
