export default {
  'page.settings.tab.info.title': '运行状态',

  'page.settings.tab.info.version': '版本信息',
  'page.settings.tab.info.version.current': '后端版本',
  'page.settings.tab.info.version.webui': 'WebUI 版本',
  'page.settings.tab.info.version.compileTime': '构建时间',
  'page.settings.tab.info.version.ReleaseType': '发行类型',
  'page.settings.tab.info.version.uptime': '运行时间',
  'page.settings.tab.info.version.plus': 'Plus 订阅',
  'page.settings.tab.info.version.plus.active': '已激活',
  'page.settings.tab.info.version.plus.inactive': '未激活',
  'page.settings.tab.info.version.webui.versionNotMatch':
    'WebUI Commit 与后端不同，这可能是由于你在使用外部 WebUI 或者浏览器缓存，请硬刷新后再试试。',

  'page.settings.tab.info.system': '系统信息',
  'page.settings.tab.info.system.os': '操作系统',
  'page.settings.tab.info.system.version': '版本',
  'page.settings.tab.info.system.cores': 'CPU 核心数',
  'page.settings.tab.info.system.memory.total': '内存总量',
  'page.settings.tab.info.system.memory.free': '内存压力',
  'page.settings.tab.info.system.memory.available': '可用',
  'page.settings.tab.info.system.memory.used': '已用',
  'page.settings.tab.info.system.load': '负载',

  'page.settings.tab.info.network': '网络',
  'page.settings.tab.info.network.internet': 'Internet 连接',
  'page.settings.tab.info.network.proxy': '使用代理',
  'page.settings.tab.info.network.reverseProxy': '反向代理',
  'page.settings.tab.info.network.clientIP': '浏览器 IP',
  'page.settings.tab.info.network.clientIP.tips':
    'PBH视角当前浏览器的 IP 地址，可用于排查反向代理的相关问题',
  'page.settings.tab.info.network.clientIP.warning':
    'PBH 获取到了一个本地的 IP 地址，这通常是非预期的并意味着您的反向代理配置有误，请检查您的反向代理配置',
  'page.settings.tab.info.network.yes': '是',
  'page.settings.tab.info.network.no': '否',
  'page.settings.tab.info.network.internet.no': '无 Internet 访问 (NAT 类型: {nat})',
  'page.settings.tab.info.network.internet.cnOnly': 'China Internet 访问 (NAT 类型: {nat})',
  'page.settings.tab.info.network.internet.globalOnly': 'Global Internet 访问 (NAT 类型: {nat})',
  'page.settings.tab.info.network.internet.full': 'Full Internet 访问 (NAT 类型: {nat})',

  'page.settings.tab.info.runtime': '运行时信息',
  'page.settings.tab.info.runtime.version': 'JVM 版本',
  'page.settings.tab.info.runtime.vendor': '提供商',
  'page.settings.tab.info.runtime.runtime': '运行时',
  'page.settings.tab.info.runtime.heapMemory': '堆内存信息',

  'page.settings.tab.info.btn': 'BTN 状态',
  'page.settings.tab.info.btn.module': '模块状态',
  'page.settings.tab.info.btn.disable': 'BTN 模块未启用',
  'page.settings.tab.info.btn.enable': '已启用',
  'page.settings.tab.info.btn.status': '状态',
  'page.settings.tab.info.btn.status.success': '配置文件获取成功',
  'page.settings.tab.info.btn.status.fail': '配置文件获取失败',
  'page.settings.tab.info.btn.status.fail.tips': '获取配置失败，这可能是配置存在问题，点击查看文档',
  'page.settings.tab.info.btn.status.configUrl': '服务器地址',
  'page.settings.tab.info.btn.abilities': '能力列表',
  'page.settings.tab.info.btn.abilities.enable': '{number}个能力已启用',
  'page.settings.tab.info.btn.abilities.tips':
    'BTN 服务端提供了多种能力，以下是当前服务器提供的能力列表：',

  'page.settings.tab.info.btn.abilities.list.lastSuccess': '最新状态',
  'page.settings.tab.info.btn.abilities.list.lastSuccess.success': '成功',
  'page.settings.tab.info.btn.abilities.list.lastSuccess.failed': '失败',
  'page.settings.tab.info.btn.abilities.list.lastSuccessTime': '上次更新时间',

  'page.settings.tab.info.restart': '重启 PeerBanHelper',
  'page.settings.tab.info.restart.hint': '重启 PeerBanHelper（按住 Shift 切换为停止）',
  'page.settings.tab.info.restart.confirm': '确定要重启 PeerBanHelper 吗？重启期间将暂时停止监控。',
  'page.settings.tab.info.restart.wait': '正在等待 PeerBanHelper 重启…',
  'page.settings.tab.info.restart.timeout': '等待重启超时，请检查服务状态。',
  'page.settings.tab.info.shutdown': '停止 PeerBanHelper',
  'page.settings.tab.info.shutdown.confirm':
    '确定要停止 PeerBanHelper 吗？停止后需在部署平台手动启动。',
  'page.settings.tab.info.shutdown.accepted':
    '停机请求已受理。重新启动 PeerBanHelper 后，请刷新页面。',
  'page.settings.tab.info.actionUnknown':
    '请求超时，操作可能已受理。请先确认服务状态，避免重复操作。',
  'page.settings.tab.info.actionFailed': '操作未能完成，请检查服务状态和平台支持的操作。',

  'page.settings.tab.info.log.button': '查看日志',
  'page.settings.tab.info.log.title': '日志',
  'page.settings.tab.info.log.enableAutoRefresh': '自动刷新:',
  'page.settings.tab.info.log.hideThreads': '隐藏线程:',
  'page.settings.tab.info.log.hideThreads.placeholder': '选择一个线程...',
  'page.settings.tab.info.log.showThread': '显示线程名:',
  'page.settings.tab.info.log.autoScorll': '自动滚动到最新:',
  'page.settings.tab.info.log.showLevel': '显示日志级别:',

  'page.settings.tab.info.downloadHeap': '开始下载堆转储文件，这需要一段时间'
}
