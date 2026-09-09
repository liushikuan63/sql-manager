<!--
  Login.vue - 登录页面
  用户输入用户名/密码 → 调用后端 /api/auth/login → 获取 JWT Token → 存入 localStorage → 跳转首页
-->
<template>
  <div class="login-container">
    <el-select v-model="selectedLocale" class="login-locale" size="small" :aria-label="t('app.language')">
      <el-option
        v-for="locale in localeOptions"
        :key="locale"
        :label="locale === 'zh-CN' ? t('language.zhCN') : t('language.enUS')"
        :value="locale"
      />
    </el-select>
    <div class="login-card">
      <h2 class="login-title">{{ t('app.name') }}</h2>
      <p class="login-subtitle">{{ t('app.tagline') }}</p>
      <el-form ref="formRef" :model="form" :rules="rules" label-width="0" @submit.prevent="handleLogin">
        <el-form-item prop="username">
          <el-input v-model="form.username" :placeholder="t('auth.username')" :prefix-icon="User" size="large" />
        </el-form-item>
        <el-form-item prop="password">
          <el-input v-model="form.password" type="password" :placeholder="t('auth.password')" :prefix-icon="Lock" size="large" show-password @keyup.enter="handleLogin" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" size="large" style="width: 100%" :loading="loading" @click="handleLogin">
            {{ t('auth.login') }}
          </el-button>
        </el-form-item>
      </el-form>
    </div>
  </div>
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
import { ref, reactive, computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { User, Lock } from '@element-plus/icons-vue'
import { useUserStore } from '@/stores/user'
import { login } from '@/api/auth'
import { getErrorMessage } from '@/utils/error'
import { activeLocale, setLocale } from '@/i18n'

const router = useRouter()
const userStore = useUserStore()
const { t } = useI18n()
const localeOptions = ['zh-CN', 'en-US']
const selectedLocale = computed({
  get: () => activeLocale.value,
  set: (value) => setLocale(value)
})
const formRef = ref(null)
const loading = ref(false)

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
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return

  loading.value = true
  try {
    const res = await login(form.username, form.password)
    // 保存 Token 和用户信息（request 已自动解包 Result.data）
    userStore.setToken(res.token)
    userStore.setUserInfo({
      id: res.userId,
      username: res.username,
      realName: res.realName,
      role: res.role
    })
    ElMessage.success(t('auth.loginSuccess'))
    router.push('/')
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
  display: flex;
  justify-content: center;
  align-items: center;
  min-height: 100vh;
  background: linear-gradient(135deg, #667eea 0%, #764ba2 100%);
}
.login-locale {
  position: absolute;
  top: 20px;
  right: 20px;
  width: 150px;
}
.login-card {
  width: 400px;
  padding: 40px;
  background: var(--el-bg-color-overlay);
  border-radius: 12px;
  box-shadow: 0 20px 60px rgba(0, 0, 0, 0.3);
}
.login-title {
  text-align: center;
  font-size: 24px;
  color: var(--el-text-color-primary);
  margin-bottom: 4px;
}
.login-subtitle {
  text-align: center;
  font-size: 14px;
  color: var(--el-text-color-secondary);
  margin-bottom: 30px;
}
</style>
