import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

// https://vite.dev/config/
export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/api': 'http://localhost:8080',
      '/ws/game': { target: 'http://localhost:8080', ws: true },
    },
  },
  build: {
    assetsDir: 'frontend-assets',
    rolldownOptions: {
      input: ['index.html', 'play.html'],
    },
  },
})
