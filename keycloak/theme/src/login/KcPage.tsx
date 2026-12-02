import { Suspense, lazy } from 'react'
import type { ClassKey } from 'keycloakify/login'
import DefaultPage from 'keycloakify/login/DefaultPage'
import type { KcContext } from './KcContext'
import { useI18n } from './i18n'
import Template from './Template'

const Login = lazy(() => import('./pages/Login'))
const Register = lazy(() => import('./pages/Register'))
const UserProfileFormFields = lazy(() => import('keycloakify/login/UserProfileFormFields'))

// Sign in and sign up are ours. Every other page (verify email, reset and
// update password, info, errors) is Keycloakify's stock markup inside our
// Template, without Keycloak's CSS, styled through the class names below.
export default function KcPage({ kcContext }: { kcContext: KcContext }) {
  const { i18n } = useI18n({ kcContext })
  const common = { i18n, Template, doUseDefaultCss: false, classes }

  return (
    <Suspense>
      {(() => {
        switch (kcContext.pageId) {
          case 'login.ftl':
            return <Login kcContext={kcContext} {...common} />
          case 'register.ftl':
            return <Register kcContext={kcContext} {...common} />
          default:
            return (
              <DefaultPage
                kcContext={kcContext}
                {...common}
                UserProfileFormFields={UserProfileFormFields}
                doMakeUserConfirmPassword
              />
            )
        }
      })()}
    </Suspense>
  )
}

const classes = {
  kcFormClass: 'form',
  kcFormGroupClass: 'field',
  kcLabelClass: 'label',
  kcInputErrorMessageClass: 'field-error',
  kcFormOptionsWrapperClass: 'small',
  kcButtonClass: 'button',
  kcButtonDefaultClass: 'button-secondary',
  kcInputClassCheckbox: 'checkbox',
  // The show-password toggle is an icon from Keycloak's CSS, which isn't loaded.
  kcFormPasswordVisibilityButtonClass: 'hidden',
} satisfies { [key in ClassKey]?: string }
