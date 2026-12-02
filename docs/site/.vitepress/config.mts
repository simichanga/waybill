import { copyFileSync, readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { dirname, join, posix, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { defineConfig, type DefaultTheme } from 'vitepress'

// The site is the repo's own Markdown, read in place: the root README and
// everything in docs/. The source dir is the repo root, so a page's URL is its
// path in the repo (docs/api.md is /docs/api) and the relative links that work
// on GitHub and in an IDE work here unchanged. Any other .md added to the repo
// outside node_modules becomes a page too.
const repo = resolve(dirname(fileURLToPath(import.meta.url)), '../../..')

const require = createRequire(import.meta.url)

// The sidebar is the index in docs/README.md: each "## " heading a group, each
// "- [Title](page.md)" line under it a link. One list to keep current, not two.
function sidebar(): DefaultTheme.SidebarItem[] {
  const groups: DefaultTheme.SidebarItem[] = []
  for (const line of readFileSync(join(repo, 'docs/README.md'), 'utf8').split(/\r?\n/)) {
    const heading = /^## (.+)$/.exec(line)
    if (heading) {
      groups.push({ text: heading[1], items: [] })
      continue
    }
    const link = /^- \[([^\]]+)\]\(([^)#]+)\.md\)/.exec(line)
    if (link && groups.length > 0) {
      groups.at(-1)!.items!.push({ text: link[1], link: posix.join('/docs', link[2]) })
    }
  }
  return groups.filter((group) => group.items!.length > 0)
}

export default defineConfig({
  title: 'Waybill developer docs',
  description: 'How Waybill works, for the people building it.',
  lang: 'en',
  srcDir: repo,
  cleanUrls: true,
  head: [['link', { rel: 'icon', type: 'image/svg+xml', href: '/favicon.svg' }]],

  themeConfig: {
    // The docs index. / redirects there too (docs/site/Caddyfile).
    logoLink: '/docs/README',
    sidebar: sidebar(),
    outline: { level: [2, 3] },
    // Built into the page, no third-party service.
    search: { provider: 'local' },
  },

  markdown: {
    // Mermaid fences become a component that draws them in the browser. The
    // Markdown stays plain ```mermaid, which GitHub renders the same way.
    config(md) {
      const fence = md.renderer.rules.fence!
      md.renderer.rules.fence = (tokens, idx, options, env, self) => {
        const token = tokens[idx]
        if (token.info.trim() === 'mermaid') {
          return `<Mermaid code="${encodeURIComponent(token.content)}" />`
        }
        return fence(tokens, idx, options, env, self)
      }
    },
  },

  vite: {
    resolve: {
      // The root README sits outside this package, where Node can't find vue
      // by walking up from the file.
      alias: { vue: dirname(require.resolve('vue/package.json')) },
    },
    build: {
      // Mermaid is big, but it's loaded only on pages that have a diagram.
      chunkSizeWarningLimit: 4000,
    },
    server: {
      // Off the LAN, and clear of the SPA's Vite on 5173.
      host: '127.0.0.1',
      port: 5174,
      strictPort: true,
    },
  },

  // VitePress copies only <srcDir>/public, which here would be the repo root.
  buildEnd(site) {
    copyFileSync(resolve(repo, 'docs/site/favicon.svg'), join(site.outDir, 'favicon.svg'))
  },
})
