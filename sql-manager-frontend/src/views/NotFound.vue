<template>
  <section class="not-found-page" aria-labelledby="not-found-title">
    <div class="not-found-card">
      <el-icon class="not-found-mark" :size="32" aria-hidden="true"><DocumentDelete /></el-icon>
      <h1 id="not-found-title">{{ t('notFound.title') }}</h1>
      <I18nT keypath="notFound.subtitle" tag="p" scope="global">
        <template #path><code dir="ltr">{{ route.path }}</code></template>
      </I18nT>
      <div class="not-found-actions">
        <router-link v-slot="{ href, navigate }" to="/dashboard" custom>
          <el-button tag="a" :href="href" type="primary" @click="navigate">
            {{ t('notFound.backHome') }}
          </el-button>
        </router-link>
        <el-button v-if="router.options.history.state?.back" @click="router.back()">
          {{ t('notFound.goBack') }}
        </el-button>
      </div>
    </div>
  </section>
</template>

<script setup>
import { useRoute, useRouter } from 'vue-router'
import { I18nT, useI18n } from 'vue-i18n'
import { DocumentDelete } from '@element-plus/icons-vue'

const route = useRoute()
const router = useRouter()
const { t } = useI18n()
</script>

<style scoped>
.not-found-page {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  place-items: center;
  min-height: 100%;
}
.not-found-card {
  width: min(100%, 520px);
  padding: clamp(16px, 5vw, 40px);
  text-align: center;
  overflow-wrap: anywhere;
  background: var(--workbench-panel);
  border: 1px solid var(--workbench-border);
  border-radius: calc(var(--workbench-radius) + 6px);
  box-shadow: var(--workbench-shadow);
}
.not-found-mark {
  width: 60px;
  height: 60px;
  margin-bottom: var(--workbench-space-2);
  color: var(--workbench-accent);
  background: var(--workbench-accent-soft);
  border-radius: 16px;
}
.not-found-card h1 {
  font-size: var(--workbench-font-title);
  font-weight: 650;
  line-height: 1.35;
}
.not-found-card p {
  margin-top: var(--workbench-space-1);
  color: var(--workbench-text-regular);
  line-height: 1.75;
}
.not-found-card code {
  color: var(--workbench-accent);
  font-family: ui-monospace, Consolas, monospace;
  user-select: all;
}
.not-found-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: var(--workbench-space-1);
  margin-top: var(--workbench-space-3);
}
.not-found-actions .el-button {
  min-width: 0;
  height: auto;
  min-height: 40px;
  margin: 0;
  white-space: normal;
  line-height: 1.4;
  text-decoration: none;
}
@media (max-height: 480px) {
  .not-found-card { padding: var(--workbench-space-2) var(--workbench-space-3); }
  .not-found-mark { width: 48px; height: 48px; margin-bottom: var(--workbench-space-1); }
  .not-found-actions { margin-top: var(--workbench-space-2); }
}
@media (max-width: 440px) {
  .not-found-actions .el-button { width: 100%; min-height: 44px; }
}
</style>
