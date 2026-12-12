import type { CommonResponse, CommonResponseWithoutData } from '@/api/model/common'
import type { Config } from '@/api/model/config'
import type { Profile } from '@/api/model/profile'
import type { BTNStatus, RunningInfo } from '@/api/model/status'
import { useEndpointStore } from '@/stores/endpoint'
import urlJoin from 'url-join'
import { getCommonHeader } from './utils'

export async function GetProfile(): Promise<CommonResponse<Profile>> {
  const endpointStore = useEndpointStore()
  await endpointStore.serverAvailable

  const url = new URL(urlJoin(endpointStore.endpoint, '/api/general/profile'), location.href)
  return fetch(url, { headers: getCommonHeader() }).then((res) => {
    endpointStore.assertResponseLogin(res)
    return res.json()
  })
}

export async function SaveProfile(config: Profile): Promise<CommonResponseWithoutData> {
  const endpointStore = useEndpointStore()
  await endpointStore.serverAvailable

  const url = new URL(urlJoin(endpointStore.endpoint, '/api/general/profile'), location.href)
  return fetch(url, {
    headers: getCommonHeader(),
    method: 'PUT',
    body: JSON.stringify(config)
  }).then((res) => {
    endpointStore.assertResponseLogin(res)
    return res.json()
  })
}

export async function GetConfig(): Promise<CommonResponse<Config>> {
  const endpointStore = useEndpointStore()
  await endpointStore.serverAvailable

  const url = new URL(urlJoin(endpointStore.endpoint, '/api/general/config'), location.href)
  return fetch(url, { headers: getCommonHeader() }).then((res) => {
    endpointStore.assertResponseLogin(res)
    return res.json()
  })
}

export async function SaveConfig(config: Config): Promise<CommonResponseWithoutData> {
  const endpointStore = useEndpointStore()
  await endpointStore.serverAvailable

  const url = new URL(urlJoin(endpointStore.endpoint, '/api/general/config'), location.href)
  return fetch(url, {
    headers: getCommonHeader(),
    method: 'PUT',
    body: JSON.stringify(config)
  }).then((res) => {
    endpointStore.assertResponseLogin(res)
    return res.json()
  })
}

export async function CheckModuleEnable(module: string): Promise<CommonResponse<boolean>> {
  const endpointStore = useEndpointStore()
  await endpointStore.serverAvailable

  const url = new URL(
    urlJoin(endpointStore.endpoint, '/api/general/checkModuleAvailable'),
    location.href
  )
  url.searchParams.set('module', module)
  return fetch(url, { headers: getCommonHeader() }).then((res) => {
    endpointStore.assertResponseLogin(res)
    return res.json()
  })
}

// The connection check can stay pending when the server is offline.
function waitForServer(available: Promise<void>, signal?: AbortSignal) {
  if (!signal) return available
  signal.throwIfAborted()
  return new Promise<void>((resolve, reject) => {
    const abort = () => reject(signal.reason)
    signal.addEventListener('abort', abort, { once: true })
    available.then(resolve, reject).finally(() => signal.removeEventListener('abort', abort))
  })
}

export async function GetRunningInfo(signal?: AbortSignal): Promise<CommonResponse<RunningInfo>> {
  const endpointStore = useEndpointStore()
  await waitForServer(endpointStore.serverAvailable, signal)

  const url = new URL(urlJoin(endpointStore.endpoint, '/api/general/status'), location.href)
  return fetch(url, { headers: getCommonHeader(), signal, cache: 'no-store' }).then((res) => {
    endpointStore.assertResponseLogin(res)
    return res.json()
  })
}

export async function RequestLifecycleAction(
  action: 'restart' | 'shutdown',
  endpoint: string
): Promise<CommonResponse<string> | null> {
  const endpointStore = useEndpointStore()
  await waitForServer(endpointStore.serverAvailable, AbortSignal.timeout(5000))
  if (endpointStore.endpoint !== endpoint) throw new DOMException('Endpoint changed', 'AbortError')

  const url = new URL(urlJoin(endpoint, '/api/general/', action), location.href)
  const signal = AbortSignal.timeout(5000)
  try {
    const res = await fetch(url, { method: 'POST', headers: getCommonHeader(), signal })
    endpointStore.assertResponseLogin(res)
    return await res.json()
  } catch (error) {
    // A lost response does not tell us whether the server accepted the action.
    if (signal.aborted) return null
    throw error
  }
}

export async function GetBtnStatus(): Promise<CommonResponse<BTNStatus>> {
  const endpointStore = useEndpointStore()
  await endpointStore.serverAvailable

  const url = new URL(urlJoin(endpointStore.endpoint, '/api/modules/btn'), location.href)
  return fetch(url, { headers: getCommonHeader() }).then((res) => {
    endpointStore.assertResponseLogin(res)
    return res.json()
  })
}

export async function GetHeapDumpFile() {
  const endpointStore = useEndpointStore()
  await endpointStore.serverAvailable

  const url = new URL(urlJoin(endpointStore.endpoint, '/api/general/heapdump'), location.href)
  if (import.meta.env.DEV) url.searchParams.set('token', endpointStore.authToken)
  return url
}
