import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import '@fontsource-variable/inter'
import './index.css'
import { KcPage } from './kc.gen'

// Keycloak puts window.kcContext on every page it renders. Without it (plain
// `npm run dev`) there is nothing to show.
createRoot(document.getElementById('root')!).render(
  <StrictMode>{window.kcContext ? <KcPage kcContext={window.kcContext} /> : <h1>No Keycloak context</h1>}</StrictMode>,
)
