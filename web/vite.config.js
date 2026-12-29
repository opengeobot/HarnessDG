import { defineConfig } from 'vite'
export default defineConfig({
  server: { proxy: { '/api': 'http://127.0.0.1:' + (process.env.DG_PORT || 52023) } },
})
