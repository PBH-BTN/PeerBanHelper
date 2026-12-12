export default {
  'page.settings.tab.info.title': '執行狀態',

  'page.settings.tab.info.version': '版本資訊',
  'page.settings.tab.info.version.current': '後端版本',
  'page.settings.tab.info.version.webui': 'WebUI 版本',
  'page.settings.tab.info.version.compileTime': '構建時間',
  'page.settings.tab.info.version.ReleaseType': '發行類型',
  'page.settings.tab.info.version.uptime': '執行時間',
  'page.settings.tab.info.version.plus': 'Plus 訂閱',
  'page.settings.tab.info.version.plus.active': '已啟用',
  'page.settings.tab.info.version.plus.inactive': '未啟用',
  'page.settings.tab.info.version.webui.versionNotMatch':
    'WebUI Commit 與後端不同，這可能是由於你在使用外部 WebUI 或者瀏覽器快取，請強制重新整理後再試試。',

  'page.settings.tab.info.system': '系統資訊',
  'page.settings.tab.info.system.os': '作業系統',
  'page.settings.tab.info.system.version': '版本',
  'page.settings.tab.info.system.cores': 'CPU 核心數',
  'page.settings.tab.info.system.memory.total': '記憶體總量',
  'page.settings.tab.info.system.memory.free': '記憶體壓力',
  'page.settings.tab.info.system.memory.available': '可用',
  'page.settings.tab.info.system.memory.used': '已用',
  'page.settings.tab.info.system.load': '負載',

  'page.settings.tab.info.network': '網路',
  'page.settings.tab.info.network.internet': 'Internet 連接',
  'page.settings.tab.info.network.proxy': '使用代理',
  'page.settings.tab.info.network.reverseProxy': '反向代理',
  'page.settings.tab.info.network.clientIP': '瀏覽器 IP',
  'page.settings.tab.info.network.clientIP.tips':
    'PBH視角目前瀏覽器的 IP 位址，可用於排查反向代理的相關問題',
  'page.settings.tab.info.network.clientIP.warning':
    'PBH 獲取到了一個本機的 IP 位址，這通常是非預期的並意味著您的反向代理配置有誤，請檢查您的反向代理配置',
  'page.settings.tab.info.network.yes': '是',
  'page.settings.tab.info.network.no': '否',
  'page.settings.tab.info.network.internet.no': '無 Internet 存取 (NAT 類型: {nat})',
  'page.settings.tab.info.network.internet.cnOnly': 'China Internet 存取 (NAT 類型: {nat})',
  'page.settings.tab.info.network.internet.globalOnly': 'Global Internet 存取 (NAT 類型: {nat})',
  'page.settings.tab.info.network.internet.full': 'Full Internet 存取 (NAT 類型: {nat})',

  'page.settings.tab.info.runtime': '執行階段資訊',
  'page.settings.tab.info.runtime.version': 'JVM 版本',
  'page.settings.tab.info.runtime.vendor': '提供商',
  'page.settings.tab.info.runtime.runtime': '執行階段',
  'page.settings.tab.info.runtime.heapMemory': '堆記憶體資訊',

  'page.settings.tab.info.btn': 'BTN 狀態',
  'page.settings.tab.info.btn.module': '模組狀態',
  'page.settings.tab.info.btn.disable': 'BTN 模組未啟用',
  'page.settings.tab.info.btn.enable': '已啟用',
  'page.settings.tab.info.btn.status': '狀態',
  'page.settings.tab.info.btn.status.success': '設定檔獲取成功',
  'page.settings.tab.info.btn.status.fail': '設定檔獲取失敗',
  'page.settings.tab.info.btn.status.fail.tips': '獲取配置失敗，這可能是配置存在問題，按此查看文件',
  'page.settings.tab.info.btn.status.configUrl': '伺服器地址',
  'page.settings.tab.info.btn.abilities': '能力列表',
  'page.settings.tab.info.btn.abilities.enable': '{number}個能力已啟用',
  'page.settings.tab.info.btn.abilities.tips':
    'BTN 服務端提供了多種能力，以下是目前伺服器提供的能力列表：',

  'page.settings.tab.info.btn.abilities.list.lastSuccess': '最新狀態',
  'page.settings.tab.info.btn.abilities.list.lastSuccess.success': '成功',
  'page.settings.tab.info.btn.abilities.list.lastSuccess.failed': '失敗',
  'page.settings.tab.info.btn.abilities.list.lastSuccessTime': '上次更新時間',

  'page.settings.tab.info.restart': '重新啟動 PeerBanHelper',
  'page.settings.tab.info.restart.hint': '重新啟動 PeerBanHelper（按住 Shift 切換為停止）',
  'page.settings.tab.info.restart.confirm':
    '確定要重新啟動 PeerBanHelper 嗎？重新啟動期間將暫停監控。',
  'page.settings.tab.info.restart.wait': '正在等待 PeerBanHelper 重新啟動…',
  'page.settings.tab.info.restart.timeout': '等待重新啟動逾時，請檢查服務狀態。',
  'page.settings.tab.info.shutdown': '停止 PeerBanHelper',
  'page.settings.tab.info.shutdown.confirm':
    '確定要停止 PeerBanHelper 嗎？停止後需在部署平台手動啟動。',
  'page.settings.tab.info.shutdown.accepted':
    '已受理停止請求。重新啟動 PeerBanHelper 後，請重新整理頁面。',
  'page.settings.tab.info.actionUnknown':
    '請求逾時，操作可能已受理。請先確認服務狀態，避免重複操作。',
  'page.settings.tab.info.actionFailed': '無法完成操作，請檢查服務狀態和平台支援的操作。',

  'page.settings.tab.info.log.button': '查看日誌',
  'page.settings.tab.info.log.title': '日誌',
  'page.settings.tab.info.log.enableAutoRefresh': '自動重新整理:',
  'page.settings.tab.info.log.hideThreads': '隱藏執行緒:',
  'page.settings.tab.info.log.hideThreads.placeholder': '選擇一個執行緒...',
  'page.settings.tab.info.log.showThread': '顯示執行緒名:',
  'page.settings.tab.info.log.autoScorll': '自動滾動到最新:',
  'page.settings.tab.info.log.showLevel': '顯示日誌級別:',

  'page.settings.tab.info.downloadHeap': '開始下載堆轉儲文件，這需要一段時間'
}
