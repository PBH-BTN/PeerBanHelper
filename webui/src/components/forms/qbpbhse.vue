<template>
  <QBittorrentForm v-model="config" />
  <a-form-item field="config.syncRules" :label="t('page.dashboard.editModal.label.syncRules')">
    <a-switch v-model="config.syncRules" />
    <template #extra>{{ t('page.dashboard.editModal.label.syncRules.description') }}</template>
  </a-form-item>
</template>

<script setup lang="ts">
import type { qBittorrentConfig } from '@/api/model/downloader'
import { useI18n } from 'vue-i18n'
import QBittorrentForm from './qbittorrent.vue'

const { t } = useI18n()
const config = defineModel<qBittorrentConfig>({ required: true })
</script>
