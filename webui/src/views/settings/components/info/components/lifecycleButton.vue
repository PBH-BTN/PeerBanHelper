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
  const abilities = props.info.abilities
  if (abilities?.gracefulshutdown && (!abilities.restart || shift.value)) return 'shutdown'
  return abilities?.restart ? 'restart' : undefined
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
        // Only needed as a fallback if the restart response times out.
        const before =
          selected === 'restart'
            ? await GetRunningInfo(AbortSignal.timeout(5000)).catch(() => null)
            : null
        if (disposed || endpointStore.endpoint !== endpoint) {
          pending.value = undefined
          return
        }
        const result = await RequestLifecycleAction(selected, endpoint)
        if (disposed || endpointStore.endpoint !== endpoint) {
          pending.value = undefined
          return
        }
        if (result === null) {
          Message.warning(t('page.settings.tab.info.actionUnknown'))
          const previous = before?.success && before.data?.peerbanhelper?.runtime_id
          if (previous) await waitForRestart(endpoint, previous)
          else pending.value = undefined
          return
        }
        if (!result.success || (selected === 'restart' && !result.data))
          throw new Error(result.message || t('page.settings.tab.info.actionFailed'))
        if (selected === 'restart') {
          await waitForRestart(endpoint, result.data)
          return
        }
        Message.info({
          content: t('page.settings.tab.info.shutdown.accepted'),
          duration: 0,
          closable: true
        })
      } catch (error) {
        pending.value = undefined
        if (disposed || endpointStore.endpoint !== endpoint) return
        Message.error(
          (error instanceof Error && error.message) || t('page.settings.tab.info.actionFailed')
        )
      }
    }
  })
}

let disposed = false
onScopeDispose(() => (disposed = true))

async function waitForRestart(endpoint: string, previous: string) {
  const message = Message.loading({
    content: t('page.settings.tab.info.restart.wait'),
    duration: 0
  })
  const deadline = Date.now() + 90000
  try {
    while (Date.now() < deadline) {
      await new Promise((resolve) => setTimeout(resolve, Math.min(2000, deadline - Date.now())))
      if (disposed || endpointStore.endpoint !== endpoint) return
      const remaining = deadline - Date.now()
      if (remaining <= 0) break
      const signal = AbortSignal.timeout(Math.min(5000, remaining))
      const status = await GetRunningInfo(signal).catch(() => null)
      if (disposed || endpointStore.endpoint !== endpoint) return
      const current = status?.data?.peerbanhelper?.runtime_id
      if (status?.success && status.data.peerbanhelper.ready && current && current !== previous) {
        location.reload()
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
