<template>
  <a-space direction="vertical" fill>
    <a-form-item
      :label="t('page.settings.tab.profile.module.enable')"
      :tooltip="t('page.settings.tab.profile.module.peerAnalyseService.swarmTracking.tips')"
      field="model.enabled"
    >
      <a-switch v-model="model.enabled" />
    </a-form-item>
    <a-form-item
      v-if="model.enabled"
      :label="
        t('page.settings.tab.profile.module.peerAnalyseService.swarmTracking.dataFlushInterval')
      "
      :tooltip="
        t('page.settings.tab.profile.module.peerAnalyseService.swarmTracking.dataFlushInterval')
      "
      field="model.data_flush_interval"
    >
      <a-input-number v-model="model.data_flush_interval" style="width: 200px">
        <template #suffix> {{ t('page.settings.tab.profile.unit.ms') }}</template>
      </a-input-number>
      <template #extra> ={{ formatMilliseconds(model.data_flush_interval) }}</template>
    </a-form-item>
    <a-form-item
      v-if="model.enabled"
      :label="
        t('page.settings.tab.profile.module.peerAnalyseService.swarmTracking.dataRetentionTime')
      "
      :tooltip="
        t(
          'page.settings.tab.profile.module.peerAnalyseService.swarmTracking.dataRetentionTime.tips'
        )
      "
      field="model.data_retention_time"
    >
      <a-input-number v-model="retentionTime" style="width: 200px">
        <template #suffix> {{ t('page.settings.tab.profile.unit.ms') }}</template>
      </a-input-number>
      <template #extra>
        {{
          retentionTime <= 0
            ? t('page.settings.tab.profile.module.peerAnalyseService.swarmTracking.disabled')
            : '=' + formatMilliseconds(retentionTime)
        }}
      </template>
    </a-form-item>
    <a-form-item
      v-if="model.enabled"
      :label="
        t('page.settings.tab.profile.module.peerAnalyseService.swarmTracking.dataCleanupInterval')
      "
      :tooltip="
        t(
          'page.settings.tab.profile.module.peerAnalyseService.swarmTracking.dataCleanupInterval.tips'
        )
      "
      field="model.data_cleanup_interval"
    >
      <a-input-number v-model="cleanupInterval" style="width: 200px">
        <template #suffix> {{ t('page.settings.tab.profile.unit.ms') }}</template>
      </a-input-number>
      <template #extra>
        {{
          cleanupInterval <= 0
            ? t('page.settings.tab.profile.module.peerAnalyseService.swarmTracking.disabled')
            : '=' + formatMilliseconds(cleanupInterval)
        }}
      </template>
    </a-form-item>
  </a-space>
</template>
<script setup lang="ts">
import type { SwarmTracking } from '@/api/model/profile'
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { formatMilliseconds } from '@/utils/time.ts'

const { t } = useI18n()
const model = defineModel<SwarmTracking>({ required: true })
const threeDays = 3 * 24 * 60 * 60 * 1000
const retentionTime = computed({
  get: () => model.value.data_retention_time ?? threeDays,
  set: (value: number | undefined) => (model.value.data_retention_time = value ?? 0)
})
const cleanupInterval = computed({
  get: () => model.value.data_cleanup_interval ?? threeDays,
  set: (value: number | undefined) => (model.value.data_cleanup_interval = value ?? 0)
})
</script>
