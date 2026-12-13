<template>
  <div class="not-found-page">
    <el-card shadow="never" class="not-found-card">
      <el-result
        icon="warning"
        :title="t('notFound.title')"
        :sub-title="t('notFound.subtitle', { path: route.fullPath })"
      >
        <template #extra>
          <el-button type="primary" @click="router.push('/dashboard')">
            {{ t('notFound.backHome') }}
          </el-button>
          <el-button @click="router.back()">
            {{ t('notFound.goBack') }}
          </el-button>
        </template>
      </el-result>
    </el-card>
  </div>
</template>

<script setup>
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'

const route = useRoute()
const router = useRouter()
const { t } = useI18n()
</script>

<style scoped>
.not-found-page {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 420px;
}
.not-found-card {
  width: 100%;
  max-width: 560px;
}
</style>
