/**
 * Vue 应用入口
 * 注册 Element Plus、Vue Router、Pinia 状态管理
 */
import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import zhCn from 'element-plus/dist/locale/zh-cn.mjs'
import * as ElementPlusIconsVue from '@element-plus/icons-vue'

import App from './App.vue'
import router from './router'

// 创建 Vue 应用实例
const app = createApp(App)

// 注册所有 Element Plus 图标为全局组件
for (const [key, component] of Object.entries(ElementPlusIconsVue)) {
  app.component(key, component)
}

// 挂载插件
app.use(createPinia())       // Pinia 状态管理
app.use(router)              // Vue Router 路由
app.use(ElementPlus, {       // Element Plus（中文语言包）
  locale: zhCn
})

// 挂载到 DOM
app.mount('#app')
