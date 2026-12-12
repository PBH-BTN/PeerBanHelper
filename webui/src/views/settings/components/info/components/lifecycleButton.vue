<template>
  <a-tooltip v-if="action" :content="tooltip">
    <a-button
      type="outline"
      :status="action === 'shutdown' ? 'danger' : 'normal'"
      :aria-label="t(`page.settings.tab.info.${action}`)"
      :disabled="!!pending"
      @click="confirmAction(action)"
    >
      <template #icon>
        <icon-poweroff v-if="action === 'shutdown'" />
        <icon-refresh v-else />
      </template>
    </a-button>
  </a-tooltip>
</template>

<script setup lang="ts">
import type { RunningInfo } from '@/api/model/status'
import { GetRunningInfo, RequestLifecycleAction } from '@/service/settings'
import { useEndpointStore } from '@/stores/endpoint'
import { Message, Modal } from '@arco-design/web-vue'
import { useEventListener, useKeyModifier } from '@vueuse/core'
import { computed, onScopeDispose, ref } from 'vue'
import { useI18n } from 'vue-i18n'

const props = defineProps<{ info: RunningInfo['peerbanhelper'] }>()
type Action = 'restart' | 'shutdown'
const { t } = useI18n()
const endpointStore = useEndpointStore()
const shift = useKeyModifier('Shift')
useEventListener(window, 'blur', () => (shift.value = false))
const pending = ref<Action>()
const action = computed(() => {
  if (pending.value) return pending.value
  if (shift.value && props.info.abilities?.gracefulshutdown) return 'shutdown'
  return props.info.abilities?.restart ? 'restart' : undefined
})
const tooltip = computed(() =>
  action.value === 'restart' && props.info.abilities?.gracefulshutdown
    ? t('page.settings.tab.info.restart.hint')
    : t(`page.settings.tab.info.${action.value}`)
)

// Capture the selected action before Shift is released in the confirmation dialog.
function confirmAction(selected: Action) {
  const endpoint = endpointStore.endpoint
  Modal.confirm({
    title: t(`page.settings.tab.info.${selected}`),
    content: t(`page.settings.tab.info.${selected}.confirm`),
    okButtonProps: { status: selected === 'shutdown' ? 'danger' : 'normal' },
    onOk: async () => {
      if (pending.value || disposed || endpointStore.endpoint !== endpoint) return
      pending.value = selected
      try {
        const result = await RequestLifecycleAction(selected)
        if (!result.success)
          throw new Error(result.message || t('page.settings.tab.info.actionFailed'))
      } catch (error) {
        pending.value = undefined
        Message.error(
          (error instanceof Error && error.message) || t('page.settings.tab.info.actionFailed')
        )
        return
      }
      if (selected === 'shutdown') {
        Message.info({
          content: t('page.settings.tab.info.shutdown.accepted'),
          duration: 0,
          closable: true
        })
        return
      }
      await waitForRestart(endpoint)
    }
  })
}

let disposed = false
onScopeDispose(() => (disposed = true))

async function waitForRestart(endpoint: string) {
  const previous = props.info.runtime_id
  const message = Message.loading({
    content: t('page.settings.tab.info.restart.wait'),
    duration: 0
  })
  const deadline = Date.now() + 90000
  try {
    while (Date.now() < deadline) {
      await new Promise((resolve) => setTimeout(resolve, 2000))
      if (disposed || endpointStore.endpoint !== endpoint) return
      const status = await GetRunningInfo(AbortSignal.timeout(5000)).catch(() => null)
      const current = status?.data?.peerbanhelper?.runtime_id
      if (status?.success && status.data.peerbanhelper.ready && current && current !== previous) {
        if (!disposed && endpointStore.endpoint === endpoint) location.reload()
        return
      }
    }
    Message.warning(t('page.settings.tab.info.restart.timeout'))
  } finally {
    message.close()
    pending.value = undefined
  }
}
</script>
