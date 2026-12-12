<template>
  <a-space direction="vertical" style="width: 70%">
    <a-typography style="text-align: left">
      <a-typography-title style="margin-top: 0">
        {{ t('page.oobe.addDownloader.title') }}
      </a-typography-title>
      <a-typography-paragraph>
        {{ t('page.oobe.addDownloader.description') }}
      </a-typography-paragraph>
    </a-typography>
    <a-form :model="config.downloader" auto-label-width>
      <a-row :gutter="16" style="display: flex; justify-content: space-between">
        <a-col :span="8">
          <a-form-item
            field="config.type"
            :label="t('page.dashboard.editModal.label.type')"
            required
          >
            <a-select
              v-model="config.downloader.config.type"
              style="width: 10em"
              :trigger-props="{ autoFitPopupMinWidth: true }"
            >
              <a-option :value="ClientTypeEnum.qBittorrent">qBittorrent</a-option>
              <a-option :value="ClientTypeEnum.qBittorrentEE">qBittorrentEE</a-option>
              <a-option :value="ClientTypeEnum.qbpbhse">qBittorrent Shield Edition</a-option>
              <a-option :value="ClientTypeEnum.BiglyBT">BiglyBT</a-option>
              <a-option :value="ClientTypeEnum.Deluge">Deluge</a-option>
              <a-option :value="ClientTypeEnum.BitComet">BitComet</a-option>
              <a-option :value="ClientTypeEnum.Aria2Next">Aria2-Next</a-option>
            </a-select>
            <template v-if="config.downloader.config.type === ClientTypeEnum.BiglyBT" #extra>
              <i18n-t keypath="page.dashboard.editModal.biglybt">
                <template #url>
                  <a href="https://github.com/PBH-BTN/PBH-Adapter-BiglyBT">{{
                    t('page.dashboard.editModal.biglybt.url')
                  }}</a>
                </template>
              </i18n-t>
            </template>
          </a-form-item>
        </a-col>
        <a-col :span="8">
          <a-popconfirm
            :content="t('page.oobe.addDownloader.scan.tooltip')"
            @before-ok="handleScanDownloader"
          >
            <a-button type="outline">
              <template #icon>
                <icon-search />
              </template>
              {{ t('page.oobe.addDownloader.scan') }}
            </a-button>
          </a-popconfirm>
        </a-col>
      </a-row>
      <component
        :is="formMap[config.downloader.config.type] as any"
        v-model="config.downloader.config"
      />
      <a-form-item v-if="config.downloader.config.type">
        <a-button :loading="testing" @click="handleTest">{{
          t('page.oobe.addDownloader.test')
        }}</a-button>
      </a-form-item>
    </a-form>
  </a-space>
</template>
<script lang="ts" setup>
import { ClientTypeEnum, configurableClientTypes } from '@/api/model/downloader'
import type { InitConfig } from '@/api/model/oobe'
import { SacnDownloader, TestDownloaderConfig } from '@/service/init'
import GenerateUUID from '@/utils/uuid'
import { Message, Modal } from '@arco-design/web-vue'
import { defineAsyncComponent, h, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import scanDownloaderModal from './scanDownloaderModal.vue'

const qbittorrentForm = defineAsyncComponent(() => import('@/components/forms/qbittorrent.vue'))
const qbittorrentEEForm = defineAsyncComponent(() => import('@/components/forms/qbittorrentee.vue'))
const biglybtForm = defineAsyncComponent(() => import('@/components/forms/biglybt.vue'))
const delugeForm = defineAsyncComponent(() => import('@/components/forms/deluge.vue'))
const bitCometForm = defineAsyncComponent(() => import('@/components/forms/bitcomet.vue'))
const aria2NextForm = defineAsyncComponent(() => import('@/components/forms/aria2next.vue'))

const formMap = {
  [ClientTypeEnum.qBittorrent]: qbittorrentForm,
  [ClientTypeEnum.qBittorrentEE]: qbittorrentEEForm,
  [ClientTypeEnum.qbpbhse]: defineAsyncComponent(() => import('@/components/forms/qbpbhse.vue')),
  [ClientTypeEnum.BiglyBT]: biglybtForm,
  [ClientTypeEnum.Deluge]: delugeForm,
  [ClientTypeEnum.BitComet]: bitCometForm,
  [ClientTypeEnum.Aria2Next]: aria2NextForm
}
const { t } = useI18n()
const config = defineModel<InitConfig>({ required: true })

const testing = ref(false)
const handleTest = async () => {
  testing.value = true
  config.value.downloader.config.endpoint.replace(/\/$/, '')
  try {
    const testResult = await TestDownloaderConfig({
      id: await GenerateUUID(),
      config: config.value.downloader.config
    })
    if (!testResult.success) throw new Error(testResult.message)
  } catch (e: unknown) {
    if (e instanceof Error) Message.error({ content: e.message, resetOnHover: true })
    return false
  } finally {
    testing.value = false
  }
  Message.success({ content: t('page.oobe.addDownloader.test.success'), resetOnHover: true })
  config.value.downloaderValid = true
}
const handleScanDownloader = async () => {
  try {
    const { data } = await SacnDownloader()
    const downloaders = data?.filter((item) => configurableClientTypes.has(item.type))
    if (!downloaders?.length) {
      Message.warning({
        content: t('page.oobe.addDownloader.scan.noDownloader'),
        resetOnHover: true
      })
      return true
    }
    if (downloaders.length === 1) {
      const item = downloaders[0]!
      config.value.downloader.config.type = item.type
      config.value.downloader.config.endpoint = `http://${item.host}:${item.port}`
      Message.success({ content: t('page.oobe.addDownloader.scan.one'), resetOnHover: true })
      return true
    }
    const { close } = Modal.info({
      title: t('page.oobe.addDownloader.scan.multi'),
      width: '60vh',
      content: () =>
        h(scanDownloaderModal, {
          downloaders,
          onSelect: (item) => {
            config.value.downloader.config.type = item.type
            config.value.downloader.config.endpoint = `http://${item.host}:${item.port}`
            close()
          }
        }),
      okText: t('page.oobe.addDownloader.scan.cancel')
    })
  } catch (e: unknown) {
    if (e instanceof Error) Message.error({ content: e.message, resetOnHover: true })
  }
  return true
}
</script>
