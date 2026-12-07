<template>
  <div class="identity-recovery">
    <el-result :icon="loading ? 'info' : 'warning'" :title="t(loading ? 'auth.identityLoading' : 'auth.identityFailed')"
      :sub-title="loading ? undefined : t('auth.identityFailedHint')">
      <template #extra>
        <el-button v-if="userStore.token" type="primary" :loading="loading" @click="retryIdentity">{{ t('auth.identityRetry') }}</el-button>
        <el-button :disabled="loading" @click="signInAgain">{{ t('auth.identitySignIn') }}</el-button>
      </template>
    </el-result>
  </div>
</template>

<script setup>
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { useUserStore } from '@/stores/user'
import { identityRedirect } from '@/utils/identityRedirect'

const userStore = useUserStore()
const router = useRouter()
const route = useRoute()
const { t } = useI18n()
const loading = computed(() => userStore.identityState === 'loading')
const destination = () => identityRedirect(route.query.redirect || route.fullPath)

async function retryIdentity() {
  if (loading.value) return
  const redirect = destination()
  try {
    await userStore.ensureIdentity()
    if (userStore.isIdentityReady) await router.replace(redirect)
    else if (!userStore.token) await router.replace({ path: '/login', query: { redirect } })
  } catch {
    // 网络错误保持可见失败态；用户可再次重试或改用登录。
  }
}

function signInAgain() {
  const redirect = destination()
  userStore.logout()
  router.replace({ path: '/login', query: { redirect } })
}
</script>

<style scoped>
.identity-recovery { min-height: 70vh; display: grid; place-items: center; padding: 24px; }
</style>
