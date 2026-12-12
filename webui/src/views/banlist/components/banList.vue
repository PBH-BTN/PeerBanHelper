<template>
  <a-space direction="vertical" fill>
    <a-space class="list-header" wrap>
      <a-typography-text>{{ t('page.banlist.banlist.description') }}</a-typography-text>
      <a-space class="list-header-right-group" wrap>
        <a-popconfirm
          type="warning"
          :content="t('page.banlist.banlist.listItem.unbanallConfirm')"
          @before-ok="handleUnban('*')"
        >
          <a-button type="secondary" :disabled="(list?.length ?? 0) === 0">
            {{ t('page.banlist.banlist.listItem.unbanall') }}
          </a-button>
        </a-popconfirm>
        <a-input-search
          :style="{ width: '250px' }"
          :placeholder="t('page.banlist.banlist.searchPlaceHolder')"
          allow-clear
          search-button
          @search="searchString = $event"
          @change="searchString = $event"
        >
          <template #suffix>
            <a-popover v-model:popup-visible="showFilters" trigger="click" position="br">
              <button
                type="button"
                class="filter-toggle"
                :class="{ active: showFilters || hasFilters }"
                :aria-label="t('page.banlist.filters')"
                :aria-expanded="showFilters"
                :title="t('page.banlist.filters')"
                @mousedown.stop
                @keydown.esc="showFilters = false"
              >
                <icon-up v-if="showFilters" />
                <icon-down v-else />
              </button>
              <template #content>
                <div class="filters" @keydown.esc="showFilters = false">
                  <a-input
                    v-for="(label, field) in filterFields"
                    :key="field"
                    v-model="filters[field]"
                    :aria-label="t(label)"
                    allow-clear
                  >
                    <template #prepend>{{ t(label) }}</template>
                  </a-input>
                  <a-space fill style="justify-content: space-between">
                    <a-typography-text type="secondary">
                      {{ t('page.banlist.filters.matches', { count: total }) }}
                    </a-typography-text>
                    <a-button type="text" :disabled="!hasFilters" @click="filters = {}">
                      {{ t('page.banlist.filters.clear') }}
                    </a-button>
                  </a-space>
                </div>
              </template>
            </a-popover>
          </template>
        </a-input-search>
      </a-space>
    </a-space>
    <!-- paginated list (no virtual scroll / infinite load) -->
    <a-list :data="list">
      <template #item="{ item }">
        <a-list-item>
          <banListItem :item="item" @unban="refresh()" @debug="selectedBan = $event.banMetadata" />
        </a-list-item>
      </template>
      <template #scroll-loading>
        <a-space v-if="loading && list.length === 0" style="height: 150px">
          <a-spin style="width: 100%" />
        </a-space>
        <a-empty v-else-if="list.length === 0" style="width: 100%; height: 150px" />
      </template>
    </a-list>

    <!-- pagination controls -->
    <a-space fill style="display: flex; justify-content: end">
      <a-pagination
        :total="total"
        :current="current"
        :page-size="pageSize"
        show-page-size
        @change="changeCurrent"
        @page-size-change="changePageSize"
      />
    </a-space>
  </a-space>
  <a-modal
    :visible="!!selectedBan"
    width="min(760px, 96vw)"
    hide-cancel
    unmount-on-close
    @cancel="selectedBan = undefined"
    @ok="selectedBan = undefined"
  >
    <template #title
      >{{ t('page.banlist.banlist.listItem.debug') }} {{ selectedBan?.peer.address.ip }}</template
    >
    <PeerCheckResults
      v-if="selectedBan"
      :results="[
        {
          moduleContext: selectedBan.context,
          action: selectedBan.banForDisconnect ? 'BAN_FOR_DISCONNECT' : 'BAN',
          duration: selectedBan.unbanAt - selectedBan.banAt,
          rule: selectedBan.rule,
          reason: selectedBan.description,
          structuredData: selectedBan.structuredData
        }
      ]"
    />
  </a-modal>
</template>

<script setup lang="ts">
import type { BanFilters, BanMetadata } from '@/api/model/banlist'
import PeerCheckResults from '@/components/peerCheckResults.vue'
import { getBanListPaginated, unbanIP } from '@/service/banList'
import { useFirstPageOnlyAutoUpdatePlugin } from '@/stores/autoUpdate'
import { useEndpointStore } from '@/stores/endpoint'
import { Message } from '@arco-design/web-vue'
import { watchDebounced } from '@vueuse/core'
import { computed, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { usePagination } from 'vue-request'
import banListItem from './banListItem.vue'
const endpointState = useEndpointStore()
const selectedBan = ref<BanMetadata>()
const searchString = ref('')
const showFilters = ref(false)
const filters = ref<BanFilters>({})
const filterFields = {
  reason: 'page.banlist.banlist.listItem.reason',
  clientName: 'page.banlist.filters.clientName',
  peerId: 'page.banlist.filters.peerId',
  country: 'page.banlist.filters.country',
  city: 'page.banlist.filters.city',
  asn: 'page.banlist.banlist.listItem.asn'
}
const hasFilters = computed(() => Object.values(filters.value).some((v) => v.trim()))
const { t } = useI18n()

const { total, data, current, pageSize, loading, changeCurrent, changePageSize, refresh, run } =
  usePagination(
    getBanListPaginated,
    {
      defaultParams: [
        {
          page: 1,
          pageSize: 10,
          search: ''
        }
      ],
      pagination: {
        currentKey: 'page',
        pageSizeKey: 'pageSize',
        totalKey: 'data.total'
      }
    },
    [useFirstPageOnlyAutoUpdatePlugin]
  )

const handleUnban = async (address: string) => {
  const { count } = await (await unbanIP(address)).data
  if (!count || count < 1) {
    Message.error({
      content: t('page.banlist.banlist.listItem.unbanUnexcepted'),
      resetOnHover: true
    })
    return false
  } else {
    Message.success({
      content: t('page.banlist.banlist.listItem.unbanSuccess', { count: count }),
      resetOnHover: true
    })
    refresh()
    return true
  }
}

watch(
  () => endpointState.endpoint,
  () => {
    refresh()
  }
)

const list = computed(() => data.value?.data.results ?? [])
watchDebounced(
  [searchString, filters],
  () =>
    run({
      page: 1,
      pageSize: pageSize.value,
      search: searchString.value,
      filters: { ...filters.value }
    }),
  { deep: true, debounce: 300 }
)
</script>

<style scoped lang="less">
.list-header {
  display: flex;
  justify-content: space-between;
}

.filter-toggle {
  display: flex;
  padding: 6px;
  margin-right: -6px;
  border: 0;
  background: transparent;
  color: inherit;
  cursor: pointer;

  &:hover,
  &.active {
    color: rgb(var(--primary-6));
  }
}

.filters {
  display: grid;
  gap: 10px;
  width: 300px;
  max-width: calc(100vw - 64px);

  :deep(.arco-input-prepend) {
    min-width: 7em;
  }
}

a {
  color: var(--color-text-1);
  text-decoration: none;
}
</style>
