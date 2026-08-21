import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import AutoImport from 'unplugin-auto-import/vite'
import Components from 'unplugin-vue-components/vite'
import { ElementPlusResolver } from 'unplugin-vue-components/resolvers'
import path from 'path'

/**
 * Vite 配置
 * - 配置 /api 代理到后端 http://localhost:8080
 * - Element Plus 按需自动导入（组件 + API）
 */
export default defineConfig({
  plugins: [
    vue(),
    // Element Plus 组件按需自动导入，无需手动 import
    AutoImport({
      resolvers: [ElementPlusResolver()],
      imports: ['vue', 'vue-router', 'pinia'],
      dts: 'src/auto-imports.d.ts'
    }),
    Components({
      // directives: true 使 v-loading 等 Element Plus 指令也按需自动导入
      // （模板中大量使用 v-loading，移除全量引入后必须开启，否则指令失效）
      resolvers: [ElementPlusResolver({ directives: true })],
      dts: 'src/components.d.ts'
    })
  ],
  resolve: {
    alias: {
      // @ 指向 src 目录，方便绝对路径引用
      '@': path.resolve(__dirname, 'src')
    }
  },
  server: {
    port: 3010,
    // 将 /api 请求代理到后端服务
    proxy: {
      '/api': {
        target: 'http://localhost:9080',
        changeOrigin: true
        // 后端接口统一以 /api 开头，无需 rewrite
      }
    }
  }
})
