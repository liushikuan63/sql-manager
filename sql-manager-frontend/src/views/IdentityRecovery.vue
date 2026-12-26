<template>
  <main class="identity-recovery" aria-labelledby="identity-title">
    <section class="identity-panel">
      <div class="identity-brand">
        <el-icon :size="24" aria-hidden="true"><Coin /></el-icon>
        {{ t('app.name') }}
      </div>
      <div role="status" aria-atomic="true">
        <h1 id="identity-title">
          <el-icon v-if="failed" aria-hidden="true"><WarningFilled /></el-icon>
          {{ title }}
        </h1>
        <p v-if="failed">{{ t('auth.identityFailedHint') }}</p>
      </div>
      <div class="identity-actions" :aria-busy="loading">
        <el-button v-if="userStore.token" type="primary" :icon="Refresh" :loading="loading" @click="retryIdentity">
          {{ t('auth.identityRetry') }}
        </el-button>
        <el-button :type="userStore.token ? 'default' : 'primary'" :disabled="loading" @click="signInAgain">
          {{ t('auth.identitySignIn') }}
        </el-button>
      </div>
    </section>
  </main>
</template>

<script setup>
import { computed, ref } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { Coin, Refresh, WarningFilled } from '@element-plus/icons-vue'
import { useUserStore } from '@/stores/user'
import { currentIdentityRedirect } from '@/utils/identityRedirect'

const userStore = useUserStore()
const router = useRouter()
const { t } = useI18n()
const retrying = ref(false)
const loading = computed(() => retrying.value || userStore.identityState === 'loading')
const failed = computed(() => !loading.value && userStore.identityState === 'error')
const title = computed(() => {
  if (loading.value) return t('auth.identityLoading')
  return failed.value ? t('auth.identityFailed') : t('auth.identityUnknown')
})

async function retryIdentity() {
  if (loading.value) return
  const redirect = currentIdentityRedirect(router)
  retrying.value = true
  try {
    await userStore.ensureIdentity()
    if (userStore.isIdentityReady) await router.replace(redirect)
    else if (!userStore.token) await router.replace({ path: '/login', query: { redirect } })
  } catch {
    // 网络错误保持可见失败态；用户可再次重试或改用登录。
  } finally {
    retrying.value = false
  }
}

function signInAgain() {
  const redirect = currentIdentityRedirect(router)
  userStore.logout()
  router.replace({ path: '/login', query: { redirect } })
}
</script>

<style scoped>
.identity-recovery {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  place-items: center;
  min-height: 100vh;
  min-height: 100dvh;
  padding: clamp(12px, 4vw, 32px);
  background:
    radial-gradient(ellipse at 15% 0%, color-mix(in srgb, var(--workbench-accent) 10%, transparent), transparent 65%),
    var(--workbench-page);
}
.identity-panel {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--workbench-space-3);
  width: min(100%, 480px);
  padding: clamp(16px, 5vw, 36px);
  overflow-wrap: anywhere;
  background: var(--workbench-panel);
  border: 1px solid var(--workbench-border);
  border-radius: calc(var(--workbench-radius) + 6px);
  box-shadow: var(--workbench-shadow);
}
.identity-brand,
.identity-panel h1 {
  display: flex;
  align-items: center;
  gap: var(--workbench-space-1);
  font-weight: 650;
  line-height: 1.35;
}
.identity-brand {
  color: var(--workbench-accent);
  font-size: var(--workbench-font-section);
}
.identity-panel h1 { font-size: var(--workbench-font-title); }
.identity-panel h1 .el-icon { color: var(--el-color-warning); }
.identity-panel p {
  margin-top: var(--workbench-space-1);
  color: var(--workbench-text-regular);
  line-height: 1.7;
}
.identity-actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--workbench-space-1);
}
.identity-actions .el-button {
  min-width: 0;
  height: auto;
  min-height: 40px;
  margin: 0;
  white-space: normal;
  line-height: 1.4;
}
@media (max-width: 440px) {
  .identity-actions .el-button { width: 100%; min-height: 44px; }
}
</style>
