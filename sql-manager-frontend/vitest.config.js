import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath } from 'node:url'

/**
 * 单元测试配置：与 vite.config.js 保持同一套 `@` 别名，但不需要自动导入插件
 * （测试文件显式 import 被测模块，显式引用比隐式全局更可靠）。
 */
export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url))
    }
  },
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/testSetup.js'],
    include: ['src/**/*.spec.js'],
    restoreMocks: true
  }
})
