import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { resolve } from 'path'

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': resolve(__dirname, 'src')
    }
  },
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://localhost:6565',
        changeOrigin: true
      }
    }
  },
  build: {
    outDir: 'dist',
    assetsDir: 'assets',
    sourcemap: false,
    // HRD-11：把第三方大依赖从入口 chunk 拆出，让首屏 JS 只含 Vue/Router/Store 运行所需部分；
    // 业务页面仍按路由懒加载，echarts / mermaid 等只有进入对应页面才下载。
    // 阈值保持 Vite 默认 500kB：拆分后若仍有个别 chunk 超限，应继续拆而不是调高阈值。
    rollupOptions: {
      output: {
        manualChunks(id) {
          if (id.includes('node_modules')) {
            if (id.includes('echarts') || id.includes('zrender')) return 'vendor-echarts'
            if (id.includes('element-plus') || id.includes('@element-plus')) return 'vendor-element-plus'
            if (id.includes('@vue/') || id.includes('/vue/') || id.includes('vue-router')
                || id.includes('pinia') || id.includes('@vueuse')) return 'vendor-vue'
          }
          return undefined
        }
      }
    }
  }
})
