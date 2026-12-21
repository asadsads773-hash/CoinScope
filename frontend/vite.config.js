import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { createOkxWebSocketProxy } from './config/okxWebSocketProxy.js'
import { createResearchProxyRoutes } from './config/proxyRoutes.js'
import { roundReportRoute } from './config/roundOne.js'

const apiTarget = process.env.VITE_API_PROXY_TARGET || 'http://localhost:8080'
const researchTarget = process.env.VITE_RESEARCH_API_PROXY_TARGET || apiTarget

export default defineConfig({
  plugins: [vue(), {
    name: 'coinscope-local-research',
    configureServer(server) { server.middlewares.use(roundReportRoute(apiTarget)) },
  }],
  build: {
    rollupOptions: {
      output: {
        manualChunks(id) {
          if (id.includes('/node_modules/echarts/')) return 'charts'
          if (id.includes('/node_modules/zrender/')) return 'chart-renderer'
        },
      },
    },
  },
  server: {
    host: '0.0.0.0',
    watch: {
      // Docker Desktop bind mounts may not forward Windows file-change events.
      usePolling: process.env.VITE_DOCKER_WATCH_POLLING === 'true',
      interval: 400,
    },
    proxy: {
      ...createResearchProxyRoutes({ apiTarget, researchTarget }),
      '^/api/quant/factors/scan(\\?|$)': { target: researchTarget, changeOrigin: true },
      '^/api/quant/live/instruments/': { target: researchTarget, changeOrigin: true },
      '^/api/crypto/watchlist(/|\\?|$)': { target: researchTarget, changeOrigin: true },
      '^/api/crypto/[^/]+/(candle-outlook|order-flow|advanced-metrics|history(/page)?)(\\?|$)': {
        target: researchTarget,
        changeOrigin: true,
      },
      '/api': {
        target: apiTarget,
        changeOrigin: true,
      },
      '/okx-ws': createOkxWebSocketProxy({
        target: process.env.VITE_OKX_WS_PROXY_TARGET || 'wss://ws.okx.com',
        httpProxy: process.env.OKX_WS_HTTP_PROXY,
      }),
    },
  },
})
