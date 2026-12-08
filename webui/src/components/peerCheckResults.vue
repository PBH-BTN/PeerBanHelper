<template>
  <a-collapse class="check-results" :default-active-key="[0]" destroy-on-hide>
    <a-collapse-item v-for="(result, index) in results" :key="index">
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
      <pre v-if="result.structuredData"><code><span
        v-for="(token, i) in jsonTokens(result.structuredData)"
        :key="i"
        :class="{ 'json-string': token.startsWith('&quot;'), 'json-key': token.endsWith(':') }"
      >{{ token }}</span></code></pre>
      <span v-else class="check-label">{{ t('page.dashboard.peerList.noDebugData') }}</span>
    </a-collapse-item>
  </a-collapse>
</template>
<script setup lang="ts">
import type { PeerCheckResult } from '@/api/model/downloader'
import { useI18n } from 'vue-i18n'

defineProps<{ results: PeerCheckResult[] }>()
const { t } = useI18n()
const jsonTokens = (value: Record<string, unknown>) =>
  JSON.stringify(value, null, 2).split(/("(?:\\.|[^"\\])*":?)/g)
</script>

<style scoped>
.check-results {
  overflow-wrap: anywhere;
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
</style>
