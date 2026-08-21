<!--
  Login.vue - 登录页面
  用户输入用户名/密码 → 调用后端 /api/auth/login → 获取 JWT Token → 存入 localStorage → 跳转首页
-->
<template>
  <div class="login-container">
    <div class="login-card">
      <h2 class="login-title">SQL 管理系统</h2>
      <p class="login-subtitle">跨库迁移工具</p>
      <el-form ref="formRef" :model="form" :rules="rules" label-width="0" @submit.prevent="handleLogin">
        <el-form-item prop="username">
          <el-input v-model="form.username" placeholder="用户名" :prefix-icon="User" size="large" />
        </el-form-item>
        <el-form-item prop="password">
          <el-input v-model="form.password" type="password" placeholder="密码" :prefix-icon="Lock" size="large" show-password @keyup.enter="handleLogin" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" size="large" style="width: 100%" :loading="loading" @click="handleLogin">
            登 录
          </el-button>
        </el-form-item>
      </el-form>
      <div class="login-hint">默认账号：admin / CHANGE_ME_ADMIN_PASSWORD</div>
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
import { ref, reactive } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { User, Lock } from '@element-plus/icons-vue'
import { useUserStore } from '@/stores/user'
import { login } from '@/api/auth'
import { getErrorMessage } from '@/utils/error'

const router = useRouter()
const userStore = useUserStore()
const formRef = ref(null)
const loading = ref(false)

const form = reactive({
  username: 'admin',
  password: 'CHANGE_ME_ADMIN_PASSWORD'
})

const rules = {
  username: [{ required: true, message: '请输入用户名', trigger: 'blur' }],
  password: [{ required: true, message: '请输入密码', trigger: 'blur' }]
}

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
    ElMessage.success('登录成功')
    router.push('/')
  } catch (err) {
    ElMessage.error(getErrorMessage(err, '登录失败，请检查用户名和密码'))
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-container {
  display: flex;
  justify-content: center;
  align-items: center;
  min-height: 100vh;
  background: linear-gradient(135deg, #667eea 0%, #764ba2 100%);
}
.login-card {
  width: 400px;
  padding: 40px;
  background: #fff;
  border-radius: 12px;
  box-shadow: 0 20px 60px rgba(0, 0, 0, 0.3);
}
.login-title {
  text-align: center;
  font-size: 24px;
  color: #333;
  margin-bottom: 4px;
}
.login-subtitle {
  text-align: center;
  font-size: 14px;
  color: #999;
  margin-bottom: 30px;
}
.login-hint {
  text-align: center;
  font-size: 12px;
  color: #aaa;
  margin-top: 12px;
}
</style>
