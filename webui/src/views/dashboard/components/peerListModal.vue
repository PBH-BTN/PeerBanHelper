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
      :scroll="{ x: 1240 }"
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
      <template #uploadSpeed="{ record }">
        <icon-arrow-up class="green" /> {{ formatFileSize(record.peer.uploadSpeed) }}/s
      </template>
      <template #downloadSpeed="{ record }">
        <icon-arrow-down class="red" /> {{ formatFileSize(record.peer.downloadSpeed) }}/s
      </template>
      <template #uploaded="{ record }">
        <icon-arrow-up class="green" /> {{ formatFileSize(record.peer.uploaded) }}
      </template>
      <template #downloaded="{ record }">
        <icon-arrow-down class="red" /> {{ formatFileSize(record.peer.downloaded) }}
      </template>
      <template #progress="{ record }">
        <a-space>
          <a-progress :percent="record.peer.progress" size="mini" />
          <a-typography-text>
            {{ (record.peer.progress * 100).toFixed(2) + '%' }}
          </a-typography-text>
        </a-space>
      </template>
      <template #actions="{ record }">
        <a-space>
          <a-button
            size="mini"
            :title="t('page.dashboard.peerList.debug')"
            :aria-label="t('page.dashboard.peerList.debug')"
            :disabled="!record.checkResults?.length"
            @click="selected = record"
          >
            <template #icon><icon-bug /></template>
          </a-button>
          <a-button
            v-if="endpointStore.isModuleEnabled('ip-address-blocker')"
            size="mini"
            status="danger"
            :title="t('page.dashboard.peerList.block')"
            :aria-label="t('page.dashboard.peerList.block')"
            @click="confirmBlock(record.peer.address.ip)"
          >
            <template #icon><icon-stop /></template>
          </a-button>
        </a-space>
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
    <PeerCheckResults v-if="selected?.checkResults" :results="selected.checkResults" />
  </a-modal>
</template>
<script setup lang="ts">
import type { PeerInfo } from '@/api/model/downloader'
import PeerCheckResults from '@/components/peerCheckResults.vue'
import CountryFlag from '@/components/countryFlag.vue'
import queryIpLink from '@/components/queryIpLink.vue'
import { ArcoI18nMessages } from '@/locale'
import { addBlackList } from '@/service/blacklist'
import { getPeer } from '@/service/downloaders'
import { useEndpointStore } from '@/stores/endpoint'
import { formatFileSize } from '@/utils/file'
import { compareIpWords, ipWords } from '@/utils/ip'
import { formatIPAddressPort } from '@/utils/string'
import { Message, Modal, type TableColumnData, type TableSortable } from '@arco-design/web-vue'
import { computed, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRequest } from 'vue-request'
const { t, locale } = useI18n()
const endpointStore = useEndpointStore()
const visible = ref(false)
const selected = ref<PeerInfo>()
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
const confirmBlock = (ip: string) => {
  Modal.confirm({
    width: 'min(464px, 92vw)',
    modalStyle: { boxSizing: 'border-box', overflowWrap: 'anywhere' },
    title: t('page.dashboard.peerList.block'),
    content: t('page.dashboard.peerList.blockConfirm', { ip }),
    okText: t('page.dashboard.peerList.block'),
    cancelText: ArcoI18nMessages[locale.value]?.modal.cancelText,
    okButtonProps: { status: 'danger' },
    onBeforeOk: async () => {
      try {
        const resp = await addBlackList(ip, 'ip')
        if (!resp.success) throw new Error(resp.message)
        Message.success(resp.message)
        return true
      } catch (error) {
        Message.error(error instanceof Error ? error.message : String(error))
        return false
      }
    }
  })
}
const sortable: TableSortable = { sortDirections: ['ascend', 'descend'] }
const addressWords = computed(
  () => new Map(data.value?.data.map(({ peer }) => [peer.address.ip, ipWords(peer.address.ip)]))
)
const columns: TableColumnData[] = [
  {
    title: () => t('page.dashboard.peerList.column.address'),
    dataIndex: 'peer.address.ip',
    slotName: 'peerAddress',
    sortable: {
      ...sortable,
      sorter: (a, b, { direction }) => {
        const left = a.peer.address
        const right = b.peer.address
        const words = addressWords.value
        const order =
          compareIpWords(words.get(left.ip)!, words.get(right.ip)!) || left.port - right.port
        return direction === 'ascend' ? order : -order
      }
    }
  },
  {
    title: () => t('page.dashboard.peerList.column.flag'),
    dataIndex: 'peer.flags',
    slotName: 'flags',
    width: 96,
    sortable
  },
  {
    title: 'Peer ID',
    dataIndex: 'peer.id',
    sortable
  },
  {
    title: () => t('page.dashboard.peerList.column.clientName'),
    dataIndex: 'peer.clientName',
    sortable
  },
  ...['uploadSpeed', 'downloadSpeed', 'uploaded', 'downloaded'].map((field) => ({
    title: () => t(`page.dashboard.peerList.column.${field}`),
    dataIndex: `peer.${field}`,
    slotName: field,
    sortable
  })),
  {
    title: () => t('page.dashboard.peerList.column.progress'),
    dataIndex: 'peer.progress',
    slotName: 'progress',
    sortable
  },
  {
    title: () => t('page.dashboard.peerList.column.actions'),
    slotName: 'actions',
    align: 'center',
    fixed: 'right',
    width: 88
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
  width: 18%;
}

.peer-table :deep(col:nth-child(4)) {
  width: 13%;
}

.peer-table :deep(.arco-table-cell) {
  overflow: hidden;
  padding-inline: 8px;
}

.peer-address {
  overflow-wrap: anywhere;
}

.red {
  color: rgb(var(--red-5));
}

.green {
  color: rgb(var(--green-5));
}
</style>
