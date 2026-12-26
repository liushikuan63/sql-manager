<!--
  Login.vue - 登录页面
  用户输入用户名/密码 → 调用后端 /api/auth/login → 获取 JWT Token → 存入 localStorage → 跳转首页
-->
<template>
  <main class="login-container" aria-labelledby="login-title">
    <header class="login-header">
      <div class="login-brand">
        <el-icon class="login-mark" :size="25" aria-hidden="true"><Coin /></el-icon>
        <div>
          <h1 id="login-title" class="login-title">{{ t('app.name') }}</h1>
          <p class="login-brand-caption">{{ t('auth.landing.platform') }}</p>
        </div>
      </div>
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
    </header>
    <div class="login-layout">
      <section class="login-story" aria-labelledby="story-title">
        <p class="login-eyebrow">DATAFORGE / {{ t('auth.landing.workspace') }}</p>
        <h2 id="story-title" class="login-story-title" :aria-label="`${t('auth.landing.headline')} ${t('auth.landing.headlineAccent')}`">
          <span>{{ t('auth.landing.headline') }}</span>
          <span class="login-story-accent">{{ t('auth.landing.headlineAccent') }}</span>
        </h2>
        <p class="login-description">{{ t('auth.landing.description') }}</p>

        <div class="data-pipeline" role="group" :aria-label="t('auth.landing.pipeline')">
          <div class="pipeline-stages">
            <div class="pipeline-endpoints">
              <p class="pipeline-stage-label">{{ t('auth.landing.sources') }}</p>
              <div class="pipeline-node">
                <el-icon aria-hidden="true"><Coin /></el-icon>
                <div><strong>{{ t('auth.landing.database') }}</strong><span>JDBC</span></div>
              </div>
              <div class="pipeline-node">
                <el-icon aria-hidden="true"><Document /></el-icon>
                <div><strong>{{ t('auth.landing.files') }}</strong><span>CSV / JSON / XLSX</span></div>
              </div>
              <div class="pipeline-node">
                <el-icon aria-hidden="true"><Connection /></el-icon>
                <div><strong>{{ t('auth.landing.http') }}</strong><span>HTTP API</span></div>
              </div>
            </div>
            <div class="pipeline-connector pipeline-connector--inputs" aria-hidden="true"><i></i><i></i><i></i></div>
            <div class="pipeline-engine">
              <div class="engine-symbol" aria-hidden="true"><el-icon><SetUp /></el-icon></div>
              <strong>{{ t('auth.landing.orchestration') }}</strong>
              <span>{{ t('auth.landing.transform') }}</span>
            </div>
            <div class="pipeline-connector pipeline-connector--outputs" aria-hidden="true"><i></i><i></i></div>
            <div class="pipeline-endpoints pipeline-endpoints--targets">
              <p class="pipeline-stage-label">{{ t('auth.landing.targets') }}</p>
              <div class="pipeline-node">
                <el-icon aria-hidden="true"><Coin /></el-icon>
                <div><strong>{{ t('auth.landing.targetDatabase') }}</strong><span>JDBC</span></div>
              </div>
              <div class="pipeline-node">
                <el-icon aria-hidden="true"><FolderOpened /></el-icon>
                <div><strong>{{ t('auth.landing.targetFiles') }}</strong><span>CSV / JSON / XLSX</span></div>
              </div>
            </div>
          </div>
        </div>

        <ul class="login-capabilities">
          <li><el-icon aria-hidden="true"><Connection /></el-icon>{{ t('auth.landing.integration') }}</li>
          <li><el-icon aria-hidden="true"><SetUp /></el-icon>{{ t('auth.landing.visualEtl') }}</li>
          <li><el-icon aria-hidden="true"><Switch /></el-icon>{{ t('auth.landing.migration') }}</li>
        </ul>
      </section>
      <section class="login-card" aria-labelledby="sign-in-title">
        <div class="login-form-heading">
          <h2 id="sign-in-title" class="login-form-title">{{ t('auth.landing.welcome') }}</h2>
          <p>{{ t('auth.landing.signInHint') }}</p>
        </div>
        <el-form class="login-form" ref="formRef" :model="form" :rules="rules" :validate-on-rule-change="false" label-position="top" hide-required-asterisk :show-message="false" @validate="onValidate" @submit.prevent="handleLogin">
          <el-form-item prop="username" :label="t('auth.username')">
            <el-input v-model="form.username" v-bind="fieldAria('username')" @input="clearError('username')" :placeholder="t('auth.username')" :prefix-icon="User" :aria-label="t('auth.username')" autocomplete="username" size="large" />
            <span v-if="invalid.username" id="login-username-error" role="alert" class="login-error">{{ t('auth.usernameRequired') }}</span>
          </el-form-item>
          <el-form-item prop="password" :label="t('auth.password')">
            <el-input v-model="form.password" v-bind="fieldAria('password')" @input="clearError('password')" type="password" :placeholder="t('auth.password')" :prefix-icon="Lock" :aria-label="t('auth.password')" autocomplete="current-password" size="large" show-password />
            <span v-if="invalid.password" id="login-password-error" role="alert" class="login-error">{{ t('auth.passwordRequired') }}</span>
          </el-form-item>
          <el-form-item class="login-submit-row">
            <el-button type="primary" size="large" class="login-submit" native-type="submit" :loading="loading">
              <span>{{ t('auth.login') }}</span><el-icon v-if="!loading" aria-hidden="true"><Right /></el-icon>
            </el-button>
          </el-form-item>
        </el-form>
        <p class="login-access-note"><el-icon aria-hidden="true"><Lock /></el-icon>{{ t('auth.landing.accountHint') }}</p>
      </section>
    </div>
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
import { User, Lock, Coin, Connection, Document, FolderOpened, SetUp, Switch, Right, Sunny, Moon, Brush, Check } from '@element-plus/icons-vue'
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
const formRef = ref(null)
const loading = ref(false)
const selectedLocale = computed({
  get: () => activeLocale.value,
  set: setLocale
})
const invalid = reactive({ username: false, password: false })
function onValidate(field, valid) {
  if (Object.hasOwn(invalid, field)) invalid[field] = !valid
}
function fieldAria(field) {
  return {
    'aria-required': 'true',
    'aria-invalid': String(invalid[field]),
    'aria-describedby': invalid[field] ? `login-${field}-error` : undefined
  }
}
function clearError(field) {
  if (!invalid[field]) return
  invalid[field] = false
  formRef.value?.clearValidate(field)
}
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
  --login-hero: color-mix(in srgb, var(--workbench-hero-from) 88%, #101a2b);
  --login-hero-soft: color-mix(in srgb, var(--workbench-hero-to) 54%, var(--login-hero));
  --login-hero-border: color-mix(in srgb, var(--workbench-hero-detail) 20%, transparent);
  position: relative;
  display: flex;
  flex-direction: column;
  min-height: 100vh;
  min-height: 100dvh;
  overflow-x: clip;
  padding: 24px clamp(20px, 5vw, 76px) clamp(34px, 8vh, 92px);
  background:
    radial-gradient(70rem 44rem at 8% 2%, color-mix(in srgb, var(--workbench-accent) 9%, transparent), transparent 72%),
    radial-gradient(60rem 42rem at 96% 100%, color-mix(in srgb, var(--workbench-nav-marker) 10%, transparent), transparent 70%),
    var(--workbench-page);
  color: var(--workbench-text);
}
.login-container::before {
  position: absolute;
  inset: 0;
  z-index: 0;
  background-image: radial-gradient(color-mix(in srgb, var(--workbench-accent) 35%, transparent) 0.75px, transparent 0.75px);
  background-size: 24px 24px;
  mask-image: linear-gradient(90deg, transparent 16%, #000 68%, transparent);
  pointer-events: none;
  content: '';
}
.login-header,
.login-layout {
  position: relative;
  width: min(100%, 1200px);
  margin-inline: auto;
}
.login-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  min-height: 56px;
  margin-bottom: 24px;
}
.login-brand { display: flex; align-items: center; gap: 13px; }
.login-mark {
  display: grid;
  width: 44px;
  height: 44px;
  flex: 0 0 auto;
  place-items: center;
  color: var(--workbench-accent);
  background: var(--workbench-accent-soft);
  border: 1px solid var(--workbench-border);
  border-radius: 13px;
}
.login-title { color: var(--workbench-text); font-size: 17px; line-height: 1.3; font-weight: 700; }
.login-brand-caption { margin-top: 2px; color: var(--workbench-text-muted); font-size: 12px; letter-spacing: 0.03em; }
.login-tools { display: flex; align-items: center; gap: 7px; }
.login-theme, .login-style { width: 40px; height: 40px; color: var(--workbench-text-regular); }
.login-locale { width: 136px; }
.login-layout {
  display: grid;
  grid-template-columns: minmax(0, 1.47fr) minmax(385px, 1fr);
  min-height: 560px;
  margin-block: auto;
  overflow: hidden;
  background: var(--workbench-panel);
  border: 1px solid var(--workbench-border);
  border-radius: 18px;
  box-shadow: 0 32px 90px color-mix(in srgb, var(--workbench-text) 12%, transparent), 0 5px 18px color-mix(in srgb, var(--workbench-text) 5%, transparent);
  animation: login-arrive 420ms cubic-bezier(0.2, 0.72, 0.25, 1) both;
}
.login-story {
  position: relative;
  display: flex;
  flex-direction: column;
  justify-content: center;
  min-width: 0;
  overflow: hidden;
  padding: clamp(32px, 4vw, 58px);
  color: var(--workbench-hero-detail);
  isolation: isolate;
  background:
    radial-gradient(ellipse at 5% 100%, color-mix(in srgb, var(--workbench-nav-marker) 19%, transparent), transparent 43%),
    radial-gradient(ellipse at 100% 5%, color-mix(in srgb, var(--workbench-hero-to) 64%, transparent), transparent 44%),
    linear-gradient(138deg, var(--login-hero), var(--login-hero-soft));
}
.login-story::before {
  content: '';
  position: absolute;
  inset: 0;
  z-index: -1;
  background-image: repeating-linear-gradient(30deg, #ffffff19 0 1px, transparent 1px 34px),
    repeating-linear-gradient(-30deg, #ffffff19 0 1px, transparent 1px 34px);
  mask-image: linear-gradient(124deg, transparent 10%, black 98%);
}
.login-eyebrow { font: 600 12px/1.5 'IBM Plex Mono', Consolas, monospace; letter-spacing: .13em; }
.login-story-title { display: flex; flex-direction: column; gap: 3px; margin-top: 20px; color: #fff; font-size: clamp(34px, 3.6vw, 48px); line-height: 1.18; font-weight: 680; letter-spacing: -.015em; }
.login-story-accent { color: var(--workbench-hero-detail); }
.login-description { margin-top: 16px; color: color-mix(in srgb, var(--workbench-hero-detail) 60%, white); font-size: 15px; line-height: 1.75; }
.data-pipeline { margin-block: 38px 32px; }
.pipeline-stages {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 9% minmax(126px, .85fr) 9% minmax(0, 1fr);
  align-items: center;
  padding-top: 24px;
}
.pipeline-endpoints { position: relative; display: grid; gap: 10px; }
.pipeline-stage-label { position: absolute; bottom: calc(100% + 8px); color: var(--workbench-hero-detail); font-size: 12px; font-weight: 550; }
.pipeline-node {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  border: 1px solid var(--login-hero-border);
  border-radius: 9px;
  background: color-mix(in srgb, var(--login-hero) 74%, var(--workbench-hero-to));
}
.pipeline-node > .el-icon { flex: none; font-size: 20px; }
.pipeline-node strong { display: block; font-size: 13px; font-weight: 550; color: white; }
.pipeline-node span { display: block; font: 11px/1.5 'IBM Plex Mono', Consolas, monospace; }
.pipeline-engine {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: center;
  padding: 20px 8px;
  border: 1px solid color-mix(in srgb, var(--workbench-hero-detail) 70%, transparent);
  border-radius: 14px;
  background: linear-gradient(155deg, var(--workbench-hero-to), var(--login-hero));
  box-shadow: inset 0 0 28px #ffffff14, 0 0 35px color-mix(in srgb, var(--workbench-nav-marker) 34%, transparent);
  text-align: center;
}
.engine-symbol { display: grid; width: 42px; height: 42px; margin-bottom: 10px; place-items: center; color: var(--workbench-hero-from); border-radius: 12px; background: var(--workbench-hero-detail); font-size: 24px; }
.pipeline-engine > strong { color: white; font-weight: 600; font-size: 15px; }
.pipeline-engine > span { margin-top: 4px; font-size: 12px; }
.pipeline-connector { position: relative; display: flex; flex-direction: column; justify-content: space-between; height: 130px; }
.pipeline-connector--outputs { height: 65px; transform: rotate(180deg); }
.pipeline-connector i { position: relative; width: 50%; height: 1px; background: var(--workbench-nav-marker); }
.pipeline-connector i:nth-child(2):not(:last-child) { width: 100%; }
.pipeline-connector::before, .pipeline-connector::after { position: absolute; content: ''; }
.pipeline-connector::before { inset: 0 0 0 50%; border-left: 1px solid var(--workbench-nav-marker); }
.pipeline-connector::after { inset: 50% 0 auto 50%; height: 1px; background: var(--workbench-nav-marker); }
.pipeline-connector i::after {
  position: absolute;
  top: -2px;
  left: 50%;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: white;
  box-shadow: 0 0 8px var(--workbench-nav-marker);
  animation: pipeline-signal 2.8s ease-in-out infinite alternate;
  content: '';
}
.pipeline-connector i:nth-child(2)::after { animation-delay: -.9s; }
.pipeline-connector i:nth-child(3)::after { animation-delay: -1.8s; }
.login-capabilities { display: flex; flex-wrap: wrap; gap: 10px 22px; padding-top: 20px; border-top: 1px solid var(--login-hero-border); list-style: none; }
.login-capabilities li { display: inline-flex; align-items: center; gap: 7px; font-size: 13px; }
.login-capabilities .el-icon { font-size: 17px; }
.login-card {
  display: flex;
  flex-direction: column;
  justify-content: center;
  min-width: 0;
  padding: clamp(34px, 4.2vw, 56px);
  background: var(--workbench-panel);
}
.login-form-heading { margin-bottom: 29px; }
.login-form-title { color: var(--workbench-text); font-size: 28px; font-weight: 680; letter-spacing: -0.015em; }
.login-form-heading > p { margin-top: 6px; color: var(--workbench-text-muted); font-size: 14px; line-height: 1.65; }
.login-error { flex-basis: 100%; margin-top: 4px; color: var(--el-color-danger); font-size: 12px; line-height: 1.45; }
.login-card :deep(.el-form-item) { margin-bottom: 20px; }
.login-card :deep(.el-form-item__label) { margin-bottom: 8px; line-height: 1.5; font-weight: 550; }
.login-card :deep(.el-input__wrapper) { min-height: 48px; border-radius: 9px; box-shadow: 0 0 0 1px var(--workbench-control-border) inset; }
.login-card :deep(.el-input__wrapper.is-focus) { box-shadow: 0 0 0 2px var(--workbench-focus) inset; }
.login-card :deep(.el-input__prefix-inner > .el-icon) { font-size: 17px; }
.login-card :deep(.login-submit-row) { margin: 27px 0 0; }
.login-submit { display: inline-flex; width: 100%; min-height: 47px; align-items: center; justify-content: center; gap: 9px; font-weight: 600; border-radius: 9px; }
.login-submit .el-icon { margin-inline-start: 9px; transition: transform 160ms ease; }
.login-submit:hover .el-icon { transform: translateX(3px); }
.login-access-note { display: flex; align-items: flex-start; gap: 7px; margin-top: 24px; color: var(--workbench-text-muted); font-size: 13px; line-height: 1.65; }
.login-access-note .el-icon { flex: 0 0 auto; margin-top: 2px; color: var(--workbench-accent); }
@keyframes login-arrive {
  from { opacity: 0; transform: translateY(8px); }
  to { opacity: 1; transform: translateY(0); }
}
@keyframes pipeline-signal {
  from { transform: translateX(-4px); opacity: 0.45; }
  to { transform: translateX(4px); opacity: 1; }
}
@media (min-width: 921px) and (max-width: 1130px) {
  .login-container { padding-inline: 3vw; }
  .login-layout { grid-template-columns: minmax(0, 1fr) 340px; }
  .login-card { padding: 32px; }
  .login-story { padding: 28px; }
  .pipeline-stages { grid-template-columns: minmax(0, 1fr) 6% minmax(114px, .86fr) 6% minmax(0, 1fr); }
  .pipeline-node { padding-inline: 7px; gap: 6px; }
  .pipeline-node > .el-icon { font-size: 16px; }
  .login-capabilities { gap: 8px 14px; }
}
@media (max-height: 800px) {
  .login-container { padding-block: 14px 22px; }
  .login-header { margin-bottom: 16px; }
  .login-story { padding-block: 30px; }
  .login-story-title { margin-top: 12px; font-size: 36px; }
  .data-pipeline { margin-block: 24px; }
}
@media (max-width: 920px) {
  .login-container { padding: 16px; }
  .login-header { min-height: 44px; margin-bottom: 20px; max-width: 520px; }
  .login-brand { gap: 9px; }
  .login-brand-caption { display: none; }
  .login-tools { gap: 2px; }
  .login-theme, .login-style { width: 34px; height: 36px; padding-inline: 0; }
  .login-locale { width: 106px; }
  .login-layout { grid-template-columns: minmax(0, 1fr); max-width: 520px; min-height: 0; border-radius: 14px; }
  .login-card { grid-row: 1; padding: 32px; }
  .login-form-heading { margin-bottom: 22px; }
  .login-form-title { font-size: 24px; }
  .login-card :deep(.el-form-item) { margin-bottom: 16px; }
  .login-card :deep(.login-submit-row) { margin-top: 22px; }
  .login-access-note { margin-top: 18px; }
  .login-story { grid-row: 2; padding: 26px 32px; }
  .login-story-title { margin-top: 12px; font-size: 27px; }
  .login-description { margin-top: 10px; font-size: 14px; }
  .data-pipeline { display: none; }
  .login-capabilities { margin-top: 18px; padding-top: 16px; gap: 8px 16px; }
}
@media (max-width: 480px) {
  .login-container { padding: 12px; }
  .login-header { margin-bottom: 14px; flex-wrap: wrap; gap: 8px; }
  .login-brand { gap: 7px; }
  .login-mark { width: 34px; height: 34px; }
  .login-title { font-size: 15px; }
  .login-locale { width: 94px; }
  .login-locale :deep(.el-select__wrapper) { padding-inline: 8px; font-size: 13px; }
  .login-card, .login-story { padding: 24px 20px; }
  .login-capabilities li { font-size: 12px; }
}
@media (prefers-reduced-motion: reduce) {
  .login-layout, .pipeline-connector i::after, .login-submit .el-icon { animation: none; transition: none; }
}
</style>
