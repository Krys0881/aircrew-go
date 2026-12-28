import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import { fileURLToPath } from 'node:url'

// Reuse the Mac app's renderer components straight from the Aircrew repo (no copies):
// import { MessageMarkdown } from '@aircrew/components/MessageMarkdown'
const mac = (dir: string) => fileURLToPath(new URL(`../ai-gram/src/${dir}`, import.meta.url))

export default defineConfig({
  plugins: [react()],
  resolve: {
    alias: {
      '@aircrew-shared': mac('shared'),          // message formats, text splitting
      '@aircrew-crew': mac('main/tdlib/crewTracker.ts'),   // who works on what, what waits for me
      '@aircrew': mac('renderer'),
    },
    // the aliased files live outside this project: resolve their deps from OUR node_modules
    dedupe: ['react', 'react-dom', 'react-markdown', 'mermaid', 'shiki', 'katex'],
  },
  server: { fs: { allow: ['..'] } },
})
