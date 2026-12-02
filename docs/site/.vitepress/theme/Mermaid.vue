<script lang="ts">
// Mermaid keeps global state, so two diagrams rendering at once can break each
// other. Every diagram on the page waits for the one before it.
let queue: Promise<void> = Promise.resolve()
let count = 0
</script>

<script setup lang="ts">
import { onMounted, ref, watch } from 'vue'
import { useData } from 'vitepress'

const props = defineProps<{ code: string }>()
const { isDark } = useData()
const svg = ref('')
const failed = ref(false)
const source = decodeURIComponent(props.code)

async function render() {
  const { default: mermaid } = await import('mermaid')
  // Labels are sized with whatever font is loaded when they're drawn. Drawn
  // before Inter arrives, they get cut off once it does.
  await document.fonts.ready
  mermaid.initialize({
    startOnLoad: false,
    securityLevel: 'strict',
    suppressErrorRendering: true,
    theme: isDark.value ? 'dark' : 'neutral',
    fontFamily: getComputedStyle(document.body).fontFamily,
  })
  svg.value = (await mermaid.render(`mermaid-${count++}`, source)).svg
  failed.value = false
}

// A failure must not reject the shared queue, or no later diagram would draw.
function draw() {
  queue = queue.then(render).catch((error) => {
    console.error('mermaid:', error)
    failed.value = true
  })
}

onMounted(draw)
watch(isDark, draw)
</script>

<template>
  <!-- A diagram that doesn't parse shows its source rather than nothing. -->
  <pre v-if="failed" class="mermaid-failed">{{ source }}</pre>
  <div v-else class="mermaid" v-html="svg" />
</template>
