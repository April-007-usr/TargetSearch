import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '')
  const port = Number(env.DEV_SERVER_PORT || 5173)
  // Windows 上原生文件通知可能遗漏外部编辑，避免继续提供修改前的模块缓存。
  const usePolling = env.DEV_USE_POLLING ? env.DEV_USE_POLLING === 'true' : process.platform === 'win32'
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error('DEV_SERVER_PORT 必须是 1–65535 的整数')
  }
  return {
    plugins: [vue()],
    server: {
      port,
      strictPort: true,
      watch: usePolling ? { usePolling: true, interval: 500 } : undefined,
      proxy: {
        '/api': {
          target: env.API_PROXY_TARGET || 'http://localhost:8080',
          changeOrigin: true,
        },
      },
    },
  }
})
