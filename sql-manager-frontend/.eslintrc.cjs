/**
 * ESLint 配置（Vue 3 + Vite，JavaScript 代码库）
 *
 * 说明：
 * - 组件与工具代码使用 unplugin-auto-import 的自动导入，因此全局符号由构建生成的
 *   .eslintrc-auto-import.json 提供，不需要关闭 no-undef 来掩盖问题；
 * - 只启用 vue3-essential 而非全部风格规则，避免把 lint 变成格式化工具；
 * - vue/multi-word-component-names 关闭：Login.vue、Dashboard.vue 等既有页面命名。
 */
module.exports = {
  root: true,
  env: {
    browser: true,
    es2022: true,
    node: true
  },
  extends: [
    'eslint:recommended',
    'plugin:vue/vue3-essential',
    './.eslintrc-auto-import.json'
  ],
  parserOptions: {
    ecmaVersion: 'latest',
    sourceType: 'module'
  },
  rules: {
    'vue/multi-word-component-names': 'off',
    'no-unused-vars': ['error', { argsIgnorePattern: '^_', caughtErrors: 'none' }],
    'no-empty': ['error', { allowEmptyCatch: true }]
  },
  ignorePatterns: [
    'dist/',
    'node_modules/',
    'src/auto-imports.d.ts',
    'src/components.d.ts'
  ]
}
