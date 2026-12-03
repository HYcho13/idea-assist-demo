import { defineConfig } from 'vite'

// base './' lets the same build run at the site root or under a path prefix such as
// daelim.minq.live/team3/ where the team backend serves it.
// In development, backend paths are proxied to a local idea-support-server (default :8080).
const target = process.env.IDEA_API_TARGET || 'http://127.0.0.1:8080'

export default defineConfig({
  base: './',
  server: { proxy: { '/app/': target, '/common/': target } },
  preview: { proxy: { '/app/': target, '/common/': target } },
})
