import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import { resolve } from 'path'

// React 版前端（v2 · Apple Design System）：开发端口 5174，API 统一代理到 8081 后端。
export default defineConfig({
  plugins: [react()],
  resolve: {
    alias: {
      '@': resolve(__dirname, 'src'),
    },
  },
  server: {
    port: 5174,
    proxy: {
      '/api': {
        target: 'http://localhost:8081',
        changeOrigin: true,
        // 小红书笔记模式沿用旧 WebSocket 任务协议，必须显式开启 ws 代理。
        ws: true,
      },
    },
  },
})
