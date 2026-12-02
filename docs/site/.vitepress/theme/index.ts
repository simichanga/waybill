import DefaultTheme from 'vitepress/theme'
import type { Theme } from 'vitepress'
import Mermaid from './Mermaid.vue'
import './custom.css'

// VitePress's own theme plus one component. Keep it that way: the site is
// Markdown, and every custom Vue file here is one more thing to maintain in a
// framework the rest of the repo doesn't use.
export default {
  extends: DefaultTheme,
  enhanceApp({ app }) {
    app.component('Mermaid', Mermaid)
  },
} satisfies Theme
