/**
 * Vue 应用入口
 *
 * 企业级按需引入策略（配合 vite.config.js 的 unplugin 自动导入）：
 * - Element Plus 组件：由 unplugin-vue-components 按模板中实际使用的
 *   el-xxx 标签自动导入（含样式），不再全量 import ElementPlus；
 * - ElMessage / ElMessageBox 等函数式 API：在各模块内显式 import，
 *   其样式无法被 unplugin 收集，需在下方手动引入；
 * - 图标：仅注册项目实际使用到的图标（新增图标需在此清单中补充），
 *   避免全量注册 290+ 图标导致打包体积膨胀；
 * - 中文语言包：通过 App.vue 根节点的 ElConfigProvider 提供。
 */
import { createApp } from 'vue'
import { createPinia } from 'pinia'

import App from './App.vue'
import router from './router'
import i18n from './i18n'

// 手动引入函数式组件的样式（unplugin 只处理模板标签与自动导入，无法覆盖手动 import 的 API）
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/message-box/style/css'

// 暗色主题变量（html 根元素挂 .dark 类时激活，见 App.vue 主题切换逻辑）
import 'element-plus/theme-chalk/dark/css-vars.css'
import './workbench.css'
import tableScroll from './directives/tableScroll'

// 项目实际使用到的 Element Plus 图标清单（按需注册）
import {
  ArrowDown, CircleCheckFilled, CircleCloseFilled, Coin, Connection, Document,
  Expand, Fold, FolderOpened, Lock, Moon, Odometer, Plus, Position, Refresh,
  Right, Search, Setting, Sunny, Switch, User, VideoPlay, WarningFilled
} from '@element-plus/icons-vue'

// 创建 Vue 应用实例
const app = createApp(App)
app.directive('table-scroll', tableScroll)

// 注册使用到的图标为全局组件（模板中以 <User /> 形式引用）
const icons = [
  ArrowDown, CircleCheckFilled, CircleCloseFilled, Coin, Connection, Document,
  Expand, Fold, FolderOpened, Lock, Moon, Odometer, Plus, Position, Refresh,
  Right, Search, Setting, Sunny, Switch, User, VideoPlay, WarningFilled
]
icons.forEach((icon) => {
  app.component(icon.name, icon)
})

// 挂载插件
app.use(createPinia())       // Pinia 状态管理
app.use(router)              // Vue Router 路由
app.use(i18n)                // 应用级国际化

// 挂载到 DOM
app.mount('#app')
