<template>
  <a-modal
    v-model:visible="visible"
    hide-cancel
    closable
    unmount-on-close
    width="min(1640px, 96vw)"
    @ok="handleOk"
    @close="cancel()"
  >
    <template #title>
      <span class="peer-title">{{ t('page.dashboard.peerList.title') + tname }}</span>
    </template>
    <a-table
      :columns="columns"
      :data="data?.data"
      :loading="!loading && !data"
      table-layout-fixed
      class="peer-table"
      :virtual-list-props="{ height: 500 }"
      :pagination="false"
    >
      <template #peerAddress="{ record }">
        <a-space direction="vertical" :wrap="false" fill>
          <div>
            <CountryFlag
              v-if="record.geo?.country?.iso"
              :iso="record.geo?.country?.iso"
              :title="`${record.geo?.country?.name ?? ''}`"
            />
            {{
              `${record.geo?.city?.name ?? ''} ${record.geo?.network?.isp ?? ''} ${record.geo?.network?.netType ?? ''}`
            }}
          </div>
          <div>
            <a-typography-text copyable code class="peer-address">
              <queryIpLink :ip="record.peer.address.ip" style="color: var(--color-text-2)">
                {{ formatIPAddressPort(record.peer.address.ip, record.peer.address.port) }}
              </queryIpLink>
            </a-typography-text>
          </div>
        </a-space>
      </template>
      <template #speed="{ record }">
        <a-space fill style="justify-content: space-between">
          <a-space fill direction="vertical">
            <a-typography-text>
              <icon-arrow-up class="green" />
              {{ formatFileSize(record.peer.uploadSpeed) }}/s
            </a-typography-text>
            <a-typography-text>
              <icon-arrow-down class="red" />
              {{ formatFileSize(record.peer.downloadSpeed) }}/s
            </a-typography-text>
          </a-space>
        </a-space>
      </template>
      <template #uploadDownload="{ record }">
        <a-space fill style="justify-content: space-between">
          <a-space fill direction="vertical">
            <a-typography-text
              ><icon-arrow-up class="green" />
              {{ formatFileSize(record.peer.uploaded) }}</a-typography-text
            >
            <a-typography-text
              ><icon-arrow-down class="red" />
              {{ formatFileSize(record.peer.downloaded) }}</a-typography-text
            >
          </a-space>
        </a-space>
      </template>
      <template #progress="{ record }">
        <a-space>
          <a-progress :percent="record.peer.progress" size="mini" />
          <a-typography-text>
            {{ (record.peer.progress * 100).toFixed(2) + '%' }}
          </a-typography-text>
        </a-space>
      </template>
      <template #debug="{ record }">
        <a-button
          size="mini"
          :title="t('page.dashboard.peerList.debug')"
          :aria-label="t('page.dashboard.peerList.debug')"
          :disabled="!record.checkResults?.length"
          @click="selected = record"
        >
          <template #icon><icon-bug /></template>
        </a-button>
      </template>
      <template #flags="{ record }">
        <p>
          {{ record.peer.flags }}
          <a-tooltip v-if="record.peer.flags">
            <template #content>
              <p v-for="description in parseFlags(record.peer.flags)" :key="description">
                {{ description }}
              </p>
            </template>
            <icon-info-circle />
          </a-tooltip>
        </p>
      </template>
    </a-table>
  </a-modal>
  <a-modal
    :visible="!!selected"
    width="min(760px, 96vw)"
    hide-cancel
    unmount-on-close
    @cancel="selected = undefined"
    @ok="selected = undefined"
  >
    <template #title
      >{{ t('page.dashboard.peerList.debug') }} {{ selected?.peer.address.ip }}</template
    >
    <a-collapse class="check-results" :default-active-key="[0]" destroy-on-hide>
      <a-collapse-item v-for="(result, index) in selected?.checkResults" :key="index">
        <template #header>
          <div>
            <strong>{{ result.moduleContext }}</strong>
            <div>
              <a-space size="mini">
                <a-tag size="small" :color="result.action === 'BAN' ? 'red' : undefined">
                  {{ result.action }}
                </a-tag>
                <a-tag size="small" :title="t('page.dashboard.peerList.banDuration')">
                  {{ result.duration }} ms
                </a-tag>
              </a-space>
            </div>
          </div>
        </template>
        <div>
          <span class="check-label">{{ t('page.dashboard.peerList.rule') }}</span>{{ result.rule }}
        </div>
        <div>
          <span class="check-label">{{ t('page.dashboard.peerList.reason') }}</span
          >{{ result.reason }}
        </div>
        <pre><code><span
          v-for="(token, i) in jsonTokens(result.structuredData)"
          :key="i"
          :class="{ 'json-string': token.startsWith('&quot;'), 'json-key': token.endsWith(':') }"
        >{{ token }}</span></code></pre>
      </a-collapse-item>
    </a-collapse>
  </a-modal>
</template>
<script setup lang="ts">
import type { PeerInfo } from '@/api/model/downloader'
import CountryFlag from '@/components/countryFlag.vue'
import queryIpLink from '@/components/queryIpLink.vue'
import { getPeer } from '@/service/downloaders'
import { formatFileSize } from '@/utils/file'
import { formatIPAddressPort } from '@/utils/string'
import { ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRequest } from 'vue-request'
const { t } = useI18n()
const visible = ref(false)
const selected = ref<PeerInfo>()
const jsonTokens = (value: Record<string, unknown>) =>
  JSON.stringify(value, null, 2).split(/("(?:\\.|[^"\\])*":?)/g)
const downloader = ref('')
const tid = ref('')
const tname = ref('')
defineExpose({
  showModal: (downloaderId: string, torrentId: string, torrentName: string) => {
    downloader.value = downloaderId
    tid.value = torrentId
    tname.value = torrentName
    visible.value = true
    run(downloaderId, torrentId)
  }
})
const handleOk = () => {
  visible.value = false
  downloader.value = ''
  tid.value = ''
}
const { data, loading, run, cancel } = useRequest(getPeer, {
  defaultParams: [downloader.value, tid.value],
  manual: true,
  pollingInterval: 1000
})
const columns = [
  {
    title: () => t('page.dashboard.peerList.column.address'),
    slotName: 'peerAddress'
  },
  {
    title: () => t('page.dashboard.peerList.column.flag'),
    slotName: 'flags'
  },
  {
    title: 'Peer ID',
    dataIndex: 'peer.id'
  },
  {
    title: () => t('page.dashboard.peerList.column.clientName'),
    dataIndex: 'peer.clientName'
  },
  {
    title: () => t('page.dashboard.peerList.column.speed'),
    slotName: 'speed'
  },
  {
    title: () => t('page.dashboard.peerList.column.uploadedDownloaded'),
    slotName: 'uploadDownload'
  },
  {
    title: () => t('page.dashboard.peerList.column.progress'),
    slotName: 'progress'
  },
  {
    title: () => t('page.dashboard.peerList.debug'),
    dataIndex: 'checkResults',
    slotName: 'debug',
    align: 'center' as const,
    width: 72
  }
]
const parseFlags = (flags: string) =>
  flags
    .split(' ')
    .map((flag) => flag + ' - ' + t('page.dashboard.peerList.column.flags.' + flag.trim()))
</script>

<style scoped>
.peer-title {
  max-width: min(1540px, calc(96vw - 88px));
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.peer-table :deep(.arco-table-header),
.peer-table :deep(.arco-table-body) {
  scrollbar-width: auto;
  scrollbar-gutter: stable;
}

.peer-table :deep(col:first-child) {
  width: 25%;
}

.peer-table :deep(col:nth-child(4)) {
  width: 18%;
}

.peer-table :deep(.arco-table-cell) {
  overflow: hidden;
}

@media (max-width: 640px) {
  .peer-table :deep(.arco-table-cell) {
    padding-inline: 2px;
  }
}

.peer-address,
.check-results {
  overflow-wrap: anywhere;
}

.check-results {
  max-height: 65vh;
  overflow: auto;
}

.check-label {
  color: var(--color-text-3);
  margin-inline-end: 8px;
}

.check-results pre {
  margin: 8px 0 0;
  padding: 8px;
  background: var(--color-fill-2);
  white-space: pre-wrap;
}

.json-string {
  color: rgb(var(--green-7));
}

.json-key {
  color: rgb(var(--arcoblue-6));
}

.red {
  color: rgb(var(--red-5));
}

.green {
  color: rgb(var(--green-5));
}
</style>
