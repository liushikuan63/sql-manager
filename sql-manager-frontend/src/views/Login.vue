<!--
  Login.vue - 登录页面
  用户输入用户名/密码 → 调用后端 /api/auth/login → 获取 JWT Token → 存入 localStorage → 跳转首页
-->
<template>
  <main class="login-container">
    <div class="login-tools">
      <el-dropdown class="appearance-dropdown" trigger="click" @command="selectStyle">
        <el-button
          class="login-style style-btn"
          text
          :aria-label="t('app.visualStyle')"
          :title="t('app.visualStyle')"
        >
          <el-icon :size="20"><Brush /></el-icon>
        </el-button>
        <template #dropdown>
          <el-dropdown-menu class="appearance-style-menu">
            <el-dropdown-item
              v-for="style in styleOptions"
              :key="style"
              :command="style"
              :class="{ 'is-active': activeStyle === style }"
              :aria-current="activeStyle === style ? 'true' : undefined"
            >
              <span :class="['style-option-swatch', `style-option-swatch--${style}`]" aria-hidden="true"></span>
              <span>{{ t(`app.styles.${style}`) }}</span>
              <el-icon v-if="activeStyle === style"><Check /></el-icon>
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
      <el-button
        class="login-theme"
        text
        :aria-label="isDark ? t('app.themeToLight') : t('app.themeToDark')"
        :title="isDark ? t('app.themeToLight') : t('app.themeToDark')"
        :aria-pressed="isDark"
        @click="toggleTheme"
      >
        <el-icon :size="20"><Sunny v-if="isDark" /><Moon v-else /></el-icon>
      </el-button>
      <el-select v-model="selectedLocale" class="login-locale" :aria-label="t('app.language')">
        <el-option
          v-for="locale in localeOptions"
          :key="locale"
          :label="locale === 'zh-CN' ? t('language.zhCN') : t('language.enUS')"
          :value="locale"
        />
      </el-select>
    </div>
    <section class="login-card" aria-labelledby="login-title">
      <div class="login-brand">
        <el-icon class="login-mark" :size="28" aria-hidden="true"><Coin /></el-icon>
        <div>
          <h1 id="login-title" class="login-title">{{ t('app.name') }}</h1>
          <p class="login-subtitle">{{ t('app.tagline') }}</p>
        </div>
      </div>
      <div class="login-visual" aria-hidden="true">
        <div class="login-flow">
          <span class="flow-node flow-node--source"><el-icon><Connection /></el-icon></span>
          <span class="flow-connector"><span class="flow-signal"></span></span>
          <span class="flow-node flow-node--target"><el-icon><Coin /></el-icon></span>
          <span class="flow-spark flow-spark--top"></span>
          <span class="flow-spark flow-spark--bottom"></span>
        </div>
      </div>
      <el-form class="login-form" ref="formRef" :model="form" :rules="rules" label-position="top" hide-required-asterisk @submit.prevent="handleLogin">
        <h2 class="login-form-title">{{ t('auth.login') }}</h2>
        <el-form-item prop="username" :label="t('auth.username')">
          <el-input v-model="form.username" :placeholder="t('auth.username')" :prefix-icon="User" :aria-label="t('auth.username')" autocomplete="username" size="large" />
        </el-form-item>
        <el-form-item prop="password" :label="t('auth.password')">
          <el-input v-model="form.password" type="password" :placeholder="t('auth.password')" :prefix-icon="Lock" :aria-label="t('auth.password')" autocomplete="current-password" size="large" show-password @keyup.enter="handleLogin" />
        </el-form-item>
        <el-form-item class="login-submit-row">
          <el-button type="primary" size="large" class="login-submit" :loading="loading" @click="handleLogin">
            {{ t('auth.login') }}
          </el-button>
        </el-form-item>
      </el-form>
    </section>
  </main>
</template>

<script setup>
/**
 * 登录页
 *
 * 交互链路：
 * 1. 表单校验通过后调用 login()（silent 模式，错误不自动弹窗，由本页展示）；
 * 2. 成功：保存 Token + 用户信息到 Pinia，跳转首页；
 * 3. 失败：提取错误信息提示（request.js 已按 silent 静默处理）。
 */
import { ref, reactive, computed, onBeforeUnmount } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { User, Lock, Coin, Connection, Sunny, Moon, Brush, Check } from '@element-plus/icons-vue'
import { useUserStore } from '@/stores/user'
import { login } from '@/api/auth'
import { getErrorMessage } from '@/utils/error'
import { activeLocale, setLocale } from '@/i18n'
import { identityRedirect } from '@/utils/identityRedirect'
import { useTheme } from '@/composables/useTheme'

const router = useRouter()
const route = useRoute()
const userStore = useUserStore()
const { t } = useI18n()
const { isDark, activeStyle, styleOptions, selectStyle, toggleTheme } = useTheme()
const localeOptions = ['zh-CN', 'en-US']
const selectedLocale = computed({
  get: () => activeLocale.value,
  set: (value) => setLocale(value)
})
const formRef = ref(null)
const loading = ref(false)
let disposed = false
onBeforeUnmount(() => { disposed = true })

const form = reactive({
  username: '',
  password: ''
})

const rules = computed(() => ({
  username: [{ required: true, message: t('auth.usernameRequired'), trigger: 'blur' }],
  password: [{ required: true, message: t('auth.passwordRequired'), trigger: 'blur' }]
}))

/**
 * 登录处理
 * - loading 防重复提交（按钮 loading 态，登录请求进行中无法重复点击）；
 * - 错误提示只在本页弹一次（API 已配置 silent，避免与拦截器双重弹窗）。
 */
const handleLogin = async () => {
  if (loading.value) return
  loading.value = true
  try {
    const valid = await formRef.value.validate().catch(() => false)
    if (!valid || disposed) return
    const res = await login(form.username, form.password)
    if (disposed) return
    // 保存 Token 和用户信息（request 已自动解包 Result.data）
    userStore.setToken(res.token)
    if (!userStore.setUserInfo(res, res.token)) {
      userStore.logout()
      throw new Error(t('auth.identityFailed'))
    }
    ElMessage.success(t('auth.loginSuccess'))
    router.replace(identityRedirect(route.query.redirect))
  } catch (err) {
    ElMessage.error(getErrorMessage(err, t('auth.loginFailed')))
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-container {
  position: relative;
  display: grid;
  place-items: center;
  min-height: 100vh;
  min-height: 100dvh;
  overflow: hidden;
  padding: 88px var(--workbench-space-3) 56px;
  background:
    radial-gradient(ellipse at 14% 54%, color-mix(in srgb, var(--workbench-accent) 13%, transparent), transparent 36rem),
    radial-gradient(ellipse at 92% 8%, color-mix(in srgb, var(--workbench-nav-marker) 13%, transparent), transparent 29rem),
    var(--workbench-page);
}
.login-container::before {
  position: absolute;
  inset: 0;
  background-image:
    linear-gradient(color-mix(in srgb, var(--workbench-accent) 7%, transparent) 1px, transparent 1px),
    linear-gradient(90deg, color-mix(in srgb, var(--workbench-accent) 7%, transparent) 1px, transparent 1px);
  background-size: 40px 40px;
  mask-image: radial-gradient(ellipse at 30% 48%, #000 0%, transparent 74%);
  pointer-events: none;
  content: '';
}
.login-container::after {
  position: absolute;
  top: 50%;
  left: -33rem;
  width: 56rem;
  aspect-ratio: 1;
  border: 1px solid color-mix(in srgb, var(--workbench-accent) 17%, transparent);
  border-radius: 50%;
  box-shadow: 0 0 0 34px color-mix(in srgb, var(--workbench-accent) 4%, transparent), 0 0 0 82px color-mix(in srgb, var(--workbench-accent) 3%, transparent);
  pointer-events: none;
  transform: translateY(-50%);
  content: '';
}
.login-tools {
  position: absolute;
  top: var(--workbench-space-3);
  right: var(--workbench-space-3);
  display: flex;
  align-items: center;
  gap: var(--workbench-space-1);
  z-index: 1;
}
.login-theme, .login-style { width: 40px; height: 40px; color: var(--workbench-text-regular); }
.login-locale { width: 144px; }
.login-card {
  position: relative;
  z-index: 1;
  width: 100%;
  max-width: 980px;
  display: grid;
  grid-template-columns: minmax(0, 0.96fr) minmax(0, 1.04fr);
  grid-template-rows: auto 1fr;
  background: var(--workbench-panel);
  border: 1px solid var(--workbench-border);
  border-radius: calc(var(--workbench-radius) + 6px);
  box-shadow: 0 32px 100px color-mix(in srgb, var(--workbench-text) 13%, transparent), 0 4px 14px color-mix(in srgb, var(--workbench-text) 5%, transparent);
  animation: login-arrive 540ms cubic-bezier(0.2, 0.75, 0.25, 1) both;
}
.login-brand {
  grid-column: 1;
  grid-row: 1;
  align-self: end;
  display: flex;
  align-items: flex-start;
  flex-direction: column;
  gap: 22px;
  padding: 48px 42px 14px;
  background: linear-gradient(155deg, color-mix(in srgb, var(--workbench-accent-soft) 72%, var(--workbench-panel)), var(--workbench-panel));
  border-top-left-radius: inherit;
}
.login-mark {
  width: 54px;
  height: 54px;
  flex-shrink: 0;
  color: var(--workbench-accent);
  background: var(--workbench-accent-soft);
  border: 1px solid var(--workbench-border);
  border-radius: 16px;
  box-shadow: inset 0 1px rgba(255, 255, 255, 0.58), 0 8px 22px color-mix(in srgb, var(--workbench-accent) 16%, transparent);
}
.login-title { font-size: var(--workbench-font-title); line-height: 1.4; font-weight: 600; color: var(--workbench-text); }
.login-subtitle { max-width: 330px; margin-top: 6px; font-size: var(--workbench-font-body); color: var(--workbench-text-muted); }
.login-visual {
  grid-column: 1;
  grid-row: 2;
  display: flex;
  align-items: center;
  min-height: 270px;
  padding: 12px 42px 38px;
  background: linear-gradient(155deg, color-mix(in srgb, var(--workbench-accent-soft) 72%, var(--workbench-panel)), var(--workbench-panel));
  border-bottom-left-radius: inherit;
}
.login-flow {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
  height: 150px;
  padding: 0 9%;
  border: 1px solid color-mix(in srgb, var(--workbench-accent) 23%, var(--workbench-border));
  border-radius: calc(var(--workbench-radius) - 2px);
  background:
    radial-gradient(circle at 28% 42%, color-mix(in srgb, var(--workbench-nav-marker) 21%, transparent), transparent 38%),
    linear-gradient(145deg, var(--workbench-panel), var(--workbench-panel-muted));
  box-shadow: inset 0 1px color-mix(in srgb, #ffffff 42%, transparent), 0 12px 28px color-mix(in srgb, var(--workbench-text) 8%, transparent);
}
.login-flow::before, .login-flow::after {
  position: absolute;
  border: 1px solid color-mix(in srgb, var(--workbench-accent) 18%, transparent);
  border-radius: 50%;
  pointer-events: none;
  content: '';
}
.login-flow::before { inset: 17px 12%; }
.login-flow::after { inset: 31px 22%; opacity: 0.7; }
.flow-node {
  position: relative;
  z-index: 1;
  display: grid;
  width: 52px;
  height: 52px;
  place-items: center;
  color: var(--workbench-accent);
  border: 1px solid var(--workbench-border);
  border-radius: 16px;
  background: var(--workbench-panel);
  box-shadow: 0 8px 22px color-mix(in srgb, var(--workbench-text) 12%, transparent);
  font-size: 22px;
}
.flow-node--target { color: var(--el-color-success); }
.flow-connector {
  position: absolute;
  left: 27%;
  right: 27%;
  height: 2px;
  background: linear-gradient(90deg, color-mix(in srgb, var(--workbench-accent) 24%, transparent), var(--workbench-accent), color-mix(in srgb, var(--workbench-accent) 24%, transparent));
  box-shadow: 0 0 10px color-mix(in srgb, var(--workbench-accent) 22%, transparent);
}
.flow-signal {
  position: absolute;
  top: -3px;
  left: 0;
  width: 8px;
  height: 8px;
  border: 2px solid var(--workbench-panel);
  border-radius: 50%;
  background: var(--workbench-accent);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--workbench-accent) 22%, transparent);
  animation: signal-travel 2.8s ease-in-out infinite alternate;
}
.flow-spark { position: absolute; width: 5px; height: 5px; border-radius: 50%; background: var(--workbench-accent); opacity: 0.55; }
.flow-spark--top { top: 25px; left: 32%; }
.flow-spark--bottom { right: 28%; bottom: 22px; width: 4px; height: 4px; opacity: 0.35; }
.login-form {
  grid-column: 2;
  grid-row: 1 / span 2;
  align-self: center;
  padding: 52px 48px;
  border-left: 1px solid var(--workbench-border);
}
.login-form-title {
  margin: 0 0 30px;
  color: var(--workbench-text);
  font-size: 22px;
  font-weight: 650;
  letter-spacing: -0.02em;
}
.login-card :deep(.el-form-item) { margin-bottom: 22px; }
.login-card :deep(.el-form-item__label) { padding-bottom: 8px; line-height: 1.5; font-weight: 550; }
.login-card :deep(.el-input__wrapper) { min-height: 46px; }
.login-card :deep(.login-submit-row) { margin: 28px 0 0; }
.login-submit { width: 100%; font-weight: 600; }
@keyframes login-arrive {
  from { opacity: 0; transform: translateY(10px) scale(0.99); }
  to { opacity: 1; transform: translateY(0) scale(1); }
}
@keyframes signal-travel {
  from { left: 0; opacity: 0.45; }
  to { left: calc(100% - 8px); opacity: 1; }
}
@media (max-width: 767px) {
  .login-container { padding: 88px 14px 36px; }
  .login-tools { top: var(--workbench-space-2); right: var(--workbench-space-2); }
  .login-card { max-width: 520px; grid-template-columns: minmax(0, 1fr); grid-template-rows: auto 125px auto; border-radius: 18px; }
  .login-brand { grid-column: 1; grid-row: 1; flex-direction: row; align-items: center; gap: 14px; padding: 24px 24px 12px; }
  .login-mark { width: 46px; height: 46px; border-radius: 14px; }
  .login-title { font-size: 20px; }
  .login-subtitle { margin-top: 2px; font-size: 12px; }
  .login-visual { grid-column: 1; grid-row: 2; min-height: 0; padding: 0 24px; }
  .login-flow { height: 104px; border-radius: 14px; }
  .flow-node { width: 42px; height: 42px; border-radius: 13px; }
  .login-form { grid-column: 1; grid-row: 3; padding: 24px; border-top: 1px solid var(--workbench-border); border-left: 0; }
  .login-form-title { margin-bottom: 22px; font-size: 20px; }
  .login-card :deep(.el-form-item) { margin-bottom: 18px; }
  .login-card :deep(.login-submit-row) { margin-top: 24px; }
}
@media (max-width: 380px) {
  .login-brand { align-items: flex-start; flex-direction: column; }
  .login-brand > div { min-width: 0; }
  .login-card { grid-template-rows: auto 100px auto; }
  .login-form { padding: 22px 20px; }
}
@media (prefers-reduced-motion: reduce) {
  .login-card, .flow-signal { animation: none; }
}
</style>
