import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'
import AutoImport from 'unplugin-auto-import/vite'
import Components from 'unplugin-vue-components/vite'
import { ElementPlusResolver } from 'unplugin-vue-components/resolvers'
import path from 'path'

/**
 * Vite 配置
 * - base 与后端 context-path 保持一致（默认 /sql-manager），生产构建产物出现在 /sql-manager/ 下
 * - dev 下将 /sql-manager/api 代理到后端（后端 context-path=/sql-manager + mvc.path=/api，无需 rewrite）
 * - Element Plus 按需自动导入（组件 + API）
 */
export default defineConfig(({ mode }) => {
  // loadEnv 使 Git 忽略的 .env.local 能在 Vite 配置阶段生效；
  // 直接读取 process.env 会遗漏 Vite 自己加载的本地环境文件。
  const env = loadEnv(mode, process.cwd(), '')
  const apiProxyTarget = process.env.VITE_API_PROXY_TARGET || env.VITE_API_PROXY_TARGET || 'http://localhost:9080'

  return {
  base: '/sql-manager/',
  plugins: [
    vue(),
    // Element Plus 组件按需自动导入，无需手动 import
    AutoImport({
      resolvers: [ElementPlusResolver()],
      imports: ['vue', 'vue-router', 'pinia'],
      dts: 'src/auto-imports.d.ts',
      // 自动导入的 API 同时生成 ESLint 全局声明，避免 lint 对 ref/computed
      // 等自动导入符号产生 no-undef 误报（也不需要用关闭规则来掩盖）。
      eslintrc: {
        enabled: true,
        filepath: './.eslintrc-auto-import.json'
      }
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
    // dev：将 /sql-manager/api 代理到后端（后端 context-path=/sql-manager + mvc.path=/api，路径保留，无需 rewrite）
    // v3.21：ws=true 同时代理 WebSocket 升级请求（实时事件通道 /sql-manager/api/ws）
    proxy: {
      '/sql-manager/api': {
        target: apiProxyTarget,
        changeOrigin: true,
        ws: true
      }
    }
  },
  build: {
    rollupOptions: {
      output: {
        /**
         * 手动分包（提升浏览器缓存命中率与首屏加载速度）：
         * - element-plus 单独 chunk：组件库体积大且低频变动，业务迭代不会使其缓存失效；
         * - vue 全家桶单独 chunk；
         * - 业务代码独立 chunk，随迭代细粒度更新。
         */
        manualChunks: {
          'element-plus': ['element-plus', '@element-plus/icons-vue'],
          'vue-vendor': ['vue', 'vue-router', 'pinia', 'axios']
        }
      }
    }
  },
  esbuild: {
    // 生产构建移除 console/debugger，避免调试日志泄露内部细节到浏览器控制台
    drop: ['console', 'debugger']
  }
  }
})
