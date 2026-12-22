<!--
  Login.vue - 登录页面
  用户输入用户名/密码 → 调用后端 /api/auth/login → 获取 JWT Token → 存入 localStorage → 跳转首页
-->
<template>
  <main class="login-container">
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
          <div class="pipeline-heading">
            <span>{{ t('auth.landing.pipeline') }}</span>
            <el-icon aria-hidden="true"><Connection /></el-icon>
          </div>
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
              <div class="engine-footer"><span></span>ETL ENGINE</div>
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
          <span class="login-form-icon" aria-hidden="true"><el-icon><Right /></el-icon></span>
          <h2 id="sign-in-title" class="login-form-title">{{ t('auth.landing.welcome') }}</h2>
          <p>{{ t('auth.landing.signInHint') }}</p>
        </div>
      <el-form class="login-form" ref="formRef" :model="form" :rules="rules" :validate-on-rule-change="false" label-position="top" hide-required-asterisk :show-message="false" @validate="onValidate" @submit.prevent="handleLogin">
        <el-form-item prop="username" :label="t('auth.username')">
          <el-input v-model="form.username" v-bind="fieldAria('username')" @input="clearError('username')" :placeholder="t('auth.username')" :prefix-icon="User" :aria-label="t('auth.username')" autocomplete="username" size="large" />
          <span v-if="invalid.username" id="login-username-error" role="alert" class="login-error">{{ t('auth.usernameRequired') }}</span>
        </el-form-item>
        <el-form-item prop="password" :label="t('auth.password')">
          <el-input v-model="form.password" v-bind="fieldAria('password')" @input="clearError('password')" type="password" :placeholder="t('auth.password')" :prefix-icon="Lock" :aria-label="t('auth.password')" autocomplete="current-password" size="large" show-password @keyup.enter="handleLogin" />
          <span v-if="invalid.password" id="login-password-error" role="alert" class="login-error">{{ t('auth.passwordRequired') }}</span>
        </el-form-item>
        <el-form-item class="login-submit-row">
          <el-button type="primary" size="large" class="login-submit" :loading="loading" @click="handleLogin">
            <span>{{ t('auth.login') }}</span><el-icon v-if="!loading" aria-hidden="true"><Right /></el-icon>
          </el-button>
        </el-form-item>
      </el-form>
        <p class="login-access-note"><el-icon aria-hidden="true"><Lock /></el-icon>{{ t('auth.landing.accountHint') }}</p>
      </section>
    </div>
    <footer class="login-footer">
      <span>{{ t('app.tagline') }}</span>
      <span>DataForge</span>
    </footer>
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
  padding: 24px clamp(20px, 5vw, 76px) 18px;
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
.login-container::after {
  position: absolute;
  inset: 0;
  z-index: 0;
  background-image:
    radial-gradient(ellipse 34rem 28rem at 104% 0%, transparent 96.8%, color-mix(in srgb, var(--workbench-accent) 11%, transparent) 97.05%, transparent 97.35%),
    radial-gradient(ellipse 25rem 19rem at -7% 104%, transparent 96.6%, color-mix(in srgb, var(--workbench-nav-marker) 13%, transparent) 96.9%, transparent 97.2%);
  opacity: 0.68;
  pointer-events: none;
  content: '';
}
.login-header,
.login-layout,
.login-footer {
  position: relative;
  z-index: 1;
  width: min(100%, 1240px);
  margin-inline: auto;
}
.login-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  min-height: 56px;
  margin-bottom: clamp(28px, 5vh, 58px);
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
.login-brand-caption { margin-top: 2px; color: var(--workbench-text-muted); font-size: 11px; letter-spacing: 0.075em; }
.login-tools { display: flex; align-items: center; gap: 7px; }
.login-theme, .login-style { width: 40px; height: 40px; color: var(--workbench-text-regular); }
.login-locale { width: 136px; }
.login-layout {
  display: grid;
  grid-template-columns: minmax(0, 1.48fr) minmax(360px, 0.85fr);
  min-height: 580px;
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
  padding: clamp(34px, 4.6vw, 66px);
  color: var(--workbench-hero-detail);
  background:
    radial-gradient(ellipse at 5% 100%, color-mix(in srgb, var(--workbench-nav-marker) 19%, transparent), transparent 43%),
    radial-gradient(ellipse at 100% 5%, color-mix(in srgb, var(--workbench-hero-to) 64%, transparent), transparent 44%),
    linear-gradient(138deg, var(--login-hero), var(--login-hero-soft));
}
.login-story::before,
.login-story::after {
  position: absolute;
  width: 380px;
  aspect-ratio: 1;
  border: 1px solid var(--login-hero-border);
  border-radius: 50%;
  pointer-events: none;
  content: '';
}
.login-story::before { top: -250px; right: -165px; box-shadow: 0 0 0 32px color-mix(in srgb, var(--workbench-hero-detail) 5%, transparent), 0 0 0 75px color-mix(in srgb, var(--workbench-hero-detail) 3%, transparent); }
.login-story::after { bottom: -325px; left: -235px; width: 450px; opacity: 0.55; }
.login-eyebrow { position: relative; z-index: 1; color: color-mix(in srgb, var(--workbench-hero-detail) 74%, white); font: 600 11px/1.4 'IBM Plex Mono', 'SFMono-Regular', Consolas, monospace; letter-spacing: 0.16em; }
.login-story-title { position: relative; z-index: 1; display: flex; flex-direction: column; margin-top: 19px; color: #fff; font-size: clamp(30px, 3.6vw, 46px); line-height: 1.2; font-weight: 680; letter-spacing: -0.045em; }
.login-story-accent { color: var(--workbench-hero-detail); }
.login-description { position: relative; z-index: 1; max-width: 470px; margin-top: 13px; color: color-mix(in srgb, var(--workbench-hero-detail) 85%, white); font-size: 14px; line-height: 1.8; }
.data-pipeline {
  position: relative;
  z-index: 1;
  margin-top: clamp(25px, 4vh, 38px);
  padding: 18px 19px 20px;
  border: 1px solid color-mix(in srgb, var(--workbench-hero-detail) 18%, transparent);
  border-radius: 13px;
  background: color-mix(in srgb, #fff 5%, transparent);
  box-shadow: inset 0 1px color-mix(in srgb, #fff 8%, transparent);
  backdrop-filter: blur(8px);
}
.pipeline-heading { display: flex; align-items: center; justify-content: space-between; color: color-mix(in srgb, var(--workbench-hero-detail) 80%, white); font-size: 11px; font-weight: 600; letter-spacing: 0.07em; }
.pipeline-heading .el-icon { font-size: 17px; }
.pipeline-stages { display: grid; grid-template-columns: minmax(0, 1fr) 32px minmax(90px, 0.9fr) 32px minmax(0, 1fr); align-items: center; margin-top: 16px; }
.pipeline-endpoints { display: flex; flex-direction: column; gap: 8px; min-width: 0; }
.pipeline-stage-label { margin-bottom: 1px; color: color-mix(in srgb, var(--workbench-hero-detail) 66%, white); font-size: 10px; }
.pipeline-node { display: flex; align-items: center; gap: 8px; min-width: 0; padding: 8px 9px; border: 1px solid color-mix(in srgb, var(--workbench-hero-detail) 16%, transparent); border-radius: 8px; background: color-mix(in srgb, #fff 7%, transparent); }
.pipeline-node > .el-icon { flex: 0 0 auto; color: var(--workbench-nav-marker); font-size: 17px; }
.pipeline-node > div { display: flex; flex-direction: column; min-width: 0; }
.pipeline-node strong { overflow: hidden; color: #fff; font-size: 10px; font-weight: 550; text-overflow: ellipsis; white-space: nowrap; }
.pipeline-node span { overflow: hidden; margin-top: 1px; color: color-mix(in srgb, var(--workbench-hero-detail) 71%, transparent); font: 9px/1.4 'IBM Plex Mono', 'SFMono-Regular', Consolas, monospace; text-overflow: ellipsis; white-space: nowrap; }
.pipeline-engine { display: flex; flex-direction: column; align-items: center; min-width: 0; padding: 12px 6px 10px; border: 1px solid color-mix(in srgb, var(--workbench-nav-marker) 31%, transparent); border-radius: 11px; background: color-mix(in srgb, var(--workbench-nav-marker) 10%, transparent); text-align: center; }
.engine-symbol { display: grid; width: 35px; height: 35px; margin-bottom: 8px; place-items: center; color: var(--workbench-nav-marker); border: 1px solid color-mix(in srgb, var(--workbench-nav-marker) 29%, transparent); border-radius: 10px; background: color-mix(in srgb, var(--workbench-nav-marker) 10%, transparent); font-size: 18px; }
.pipeline-engine > strong { color: #fff; font-size: 10px; font-weight: 600; }
.pipeline-engine > span { margin-top: 3px; color: color-mix(in srgb, var(--workbench-hero-detail) 76%, white); font-size: 9px; }
.engine-footer { display: flex; align-items: center; gap: 5px; margin-top: 9px; color: color-mix(in srgb, var(--workbench-hero-detail) 65%, white); font: 8px/1.4 'IBM Plex Mono', 'SFMono-Regular', Consolas, monospace; letter-spacing: 0.05em; }
.engine-footer > span { width: 5px; height: 5px; border-radius: 50%; background: #61dbad; box-shadow: 0 0 9px #61dbad; }
.pipeline-connector { display: flex; flex-direction: column; justify-content: center; gap: 20px; padding-inline: 3px; }
.pipeline-connector i { position: relative; height: 1px; background: linear-gradient(90deg, color-mix(in srgb, var(--workbench-nav-marker) 20%, transparent), color-mix(in srgb, var(--workbench-nav-marker) 68%, transparent)); }
.pipeline-connector--outputs i { background: linear-gradient(90deg, color-mix(in srgb, var(--workbench-nav-marker) 68%, transparent), color-mix(in srgb, var(--workbench-nav-marker) 20%, transparent)); }
.pipeline-connector i::after { position: absolute; top: -2px; left: 50%; width: 5px; height: 5px; border-radius: 50%; background: var(--workbench-nav-marker); box-shadow: 0 0 8px var(--workbench-nav-marker); animation: pipeline-signal 2.8s ease-in-out infinite alternate; content: ''; }
.pipeline-connector--inputs i:nth-child(2) { animation-delay: -0.9s; }
.pipeline-connector--inputs i:nth-child(3) { animation-delay: -1.8s; }
.login-capabilities { position: relative; z-index: 1; display: flex; flex-wrap: wrap; gap: 10px 21px; margin-top: 22px; padding: 0; list-style: none; }
.login-capabilities li { display: inline-flex; align-items: center; gap: 7px; color: color-mix(in srgb, var(--workbench-hero-detail) 85%, white); font-size: 11px; }
.login-capabilities .el-icon { color: var(--workbench-nav-marker); font-size: 15px; }
.login-card {
  display: flex;
  flex-direction: column;
  justify-content: center;
  min-width: 0;
  padding: clamp(34px, 4.2vw, 56px);
  background: var(--workbench-panel);
}
.login-form-heading { margin-bottom: 29px; }
.login-form-icon { display: grid; width: 39px; height: 39px; margin-bottom: 20px; place-items: center; color: var(--workbench-accent); border: 1px solid var(--workbench-border); border-radius: 11px; background: var(--workbench-accent-soft); font-size: 18px; }
.login-form-title { color: var(--workbench-text); font-size: 24px; font-weight: 680; letter-spacing: -0.035em; }
.login-form-heading > p { margin-top: 6px; color: var(--workbench-text-muted); font-size: 13px; line-height: 1.65; }
.login-error { flex-basis: 100%; margin-top: 4px; color: var(--el-color-danger); font-size: 12px; line-height: 1.45; }
.login-card :deep(.el-form-item) { margin-bottom: 20px; }
.login-card :deep(.el-form-item__label) { padding-bottom: 8px; line-height: 1.5; font-weight: 550; }
.login-card :deep(.el-input__wrapper) { min-height: 48px; border-radius: 9px; box-shadow: 0 0 0 1px var(--workbench-border) inset; }
.login-card :deep(.el-input__wrapper.is-focus) { box-shadow: 0 0 0 2px var(--workbench-focus) inset; }
.login-card :deep(.el-input__prefix-inner > .el-icon) { font-size: 17px; }
.login-card :deep(.login-submit-row) { margin: 27px 0 0; }
.login-submit { display: inline-flex; width: 100%; min-height: 47px; align-items: center; justify-content: center; gap: 9px; font-weight: 600; border-radius: 9px; }
.login-submit .el-icon { transition: transform 160ms ease; }
.login-submit:hover .el-icon { transform: translateX(3px); }
.login-access-note { display: flex; align-items: flex-start; gap: 7px; margin-top: 24px; color: var(--workbench-text-muted); font-size: 11px; line-height: 1.65; }
.login-access-note .el-icon { flex: 0 0 auto; margin-top: 2px; color: var(--workbench-accent); }
.login-footer { display: flex; justify-content: space-between; margin-top: clamp(24px, 5vh, 50px); color: var(--workbench-text-muted); font-size: 11px; }
.login-footer span:last-child { font-family: 'IBM Plex Mono', 'SFMono-Regular', Consolas, monospace; letter-spacing: 0.09em; }
@keyframes login-arrive {
  from { opacity: 0; transform: translateY(8px); }
  to { opacity: 1; transform: translateY(0); }
}
@keyframes pipeline-signal {
  from { transform: translateX(-4px); opacity: 0.45; }
  to { transform: translateX(4px); opacity: 1; }
}
@media (max-width: 1040px) {
  .login-layout { grid-template-columns: minmax(0, 1.24fr) minmax(340px, 0.9fr); }
  .login-story { padding: 36px; }
  .login-card { padding: 36px; }
  .pipeline-stages { grid-template-columns: minmax(0, 1fr) 21px minmax(80px, 0.88fr) 21px minmax(0, 1fr); }
  .pipeline-node { gap: 6px; padding-inline: 7px; }
}
@media (min-width: 761px) and (max-height: 800px) {
  .login-header { margin-bottom: 22px; }
  .login-footer { margin-top: 22px; }
}
@media (max-width: 760px) {
  .login-container { padding: 16px 16px 14px; }
  .login-header { min-height: 48px; margin-bottom: 20px; }
  .login-mark { width: 40px; height: 40px; }
  .login-brand { gap: 10px; }
  .login-brand-caption { font-size: 10px; }
  .login-tools { gap: 2px; }
  .login-theme, .login-style { width: 36px; height: 36px; }
  .login-locale { width: 112px; }
  .login-layout { grid-template-columns: minmax(0, 1fr); max-width: 520px; min-height: 0; margin-block: 0 auto; border-radius: 15px; }
  .login-container::after { opacity: 0.42; }
  .login-story { padding: 27px 26px 23px; }
  .login-story-title { margin-top: 10px; font-size: clamp(27px, 7vw, 36px); }
  .login-description { margin-top: 8px; font-size: 12px; }
  .data-pipeline { margin-top: 18px; padding: 13px 12px 14px; }
  .pipeline-stages { grid-template-columns: minmax(0, 1fr) 24px minmax(78px, 0.82fr) 24px minmax(0, 1fr); margin-top: 11px; }
  .pipeline-node { gap: 5px; padding: 7px 5px; }
  .pipeline-node > .el-icon { font-size: 14px; }
  .pipeline-node strong { font-size: 9px; }
  .pipeline-node span { font-size: 8px; }
  .pipeline-engine { padding-inline: 4px; }
  .login-capabilities { gap: 8px 15px; margin-top: 15px; }
  .login-capabilities li { font-size: 10px; }
  .login-card { grid-row: 1; padding: 28px 26px 23px; }
  .login-story { grid-row: 2; }
  .login-form-heading { margin-bottom: 20px; }
  .login-form-icon { width: 33px; height: 33px; margin-bottom: 12px; }
  .login-form-title { font-size: 21px; }
  .login-card :deep(.el-form-item) { margin-bottom: 16px; }
  .login-card :deep(.login-submit-row) { margin-top: 21px; }
  .login-access-note { margin-top: 17px; }
  .login-footer { max-width: 520px; margin-top: 18px; }
}
@media (max-width: 400px) {
  .login-container { padding-inline: 12px; }
  .login-mark { width: 35px; height: 35px; }
  .login-title { font-size: 15px; }
  .login-brand-caption { max-width: 150px; font-size: 9px; letter-spacing: 0.025em; }
  .login-theme, .login-style { width: 31px; }
  .login-locale { width: 99px; }
  .login-layout { border-radius: 12px; }
  .login-story { padding: 23px 18px 18px; }
  .login-eyebrow { font-size: 9px; }
  .login-story-title { font-size: 27px; }
  .pipeline-stages { grid-template-columns: minmax(0, 1fr) 15px minmax(68px, 0.8fr) 15px minmax(0, 1fr); }
  .pipeline-node { gap: 4px; padding-inline: 4px; }
  .pipeline-node strong { font-size: 8px; }
  .pipeline-node span { font-size: 7px; }
  .pipeline-engine > strong { font-size: 9px; }
  .login-capabilities { gap: 8px 11px; }
  .login-capabilities li { gap: 5px; font-size: 9px; }
  .login-card { padding-inline: 18px; }
}
@media (max-width: 360px) {
  .login-header { gap: 8px; margin-bottom: 12px; }
  .login-brand-caption, .login-form-icon { display: none; }
  .login-brand { gap: 6px; }
  .login-card { padding-block: 20px; }
  .login-footer { flex-wrap: wrap; gap: 6px; }
}
@media (prefers-reduced-motion: reduce) {
  .login-layout, .pipeline-connector i::after, .login-submit .el-icon { animation: none; transition: none; }
}
</style>
