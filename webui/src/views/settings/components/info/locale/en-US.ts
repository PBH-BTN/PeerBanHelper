export default {
  'page.settings.tab.info.title': 'Running Status',

  'page.settings.tab.info.version': 'Version Info',
  'page.settings.tab.info.version.current': 'Backend Version',
  'page.settings.tab.info.version.webui': 'WebUI Version',
  'page.settings.tab.info.version.compileTime': 'Build Time',
  'page.settings.tab.info.version.ReleaseType': 'Release Type',
  'page.settings.tab.info.version.uptime': 'Uptime',
  'page.settings.tab.info.version.plus': 'Plus Subscription',
  'page.settings.tab.info.version.plus.active': 'Active',
  'page.settings.tab.info.version.plus.inactive': 'Inactive',
  'page.settings.tab.info.version.webui.versionNotMatch':
    'WebUI Commit is different from the backend, this may be due to you using an external WebUI or browser cache, please hard refresh and try again.',

  'page.settings.tab.info.system': 'System Info',
  'page.settings.tab.info.system.os': 'OS',
  'page.settings.tab.info.system.version': 'Version',
  'page.settings.tab.info.system.cores': 'CPU Cores',
  'page.settings.tab.info.system.memory.total': 'Memory Total',
  'page.settings.tab.info.system.memory.free': 'Memory pressure',
  'page.settings.tab.info.system.memory.available': 'Available',
  'page.settings.tab.info.system.memory.used': 'Used',
  'page.settings.tab.info.system.load': 'Load',

  'page.settings.tab.info.network': 'Network',
  'page.settings.tab.info.network.internet': 'Internet Access',
  'page.settings.tab.info.network.proxy': 'Use Proxy',
  'page.settings.tab.info.network.reverseProxy': 'Reverse Proxy',
  'page.settings.tab.info.network.clientIP': 'Client IP',
  'page.settings.tab.info.network.clientIP.tips':
    'The IP address of the browser from the perspective of PBH, which can be used to troubleshoot issues related to reverse proxies',
  'page.settings.tab.info.network.clientIP.warning':
    'PBH has obtained a local IP address, which usually does not expected and indicates that your reverse proxy configuration is incorrect. Please check it.',
  'page.settings.tab.info.network.yes': 'Yes',
  'page.settings.tab.info.network.no': 'No',
  'page.settings.tab.info.network.internet.no': 'No Internet Access (NAT Type: {nat})',
  'page.settings.tab.info.network.internet.cnOnly': 'China Internet Access (NAT Type: {nat})',
  'page.settings.tab.info.network.internet.globalOnly': 'Global Internet Access (NAT Type: {nat})',
  'page.settings.tab.info.network.internet.full': 'Full Internet Access (NAT Type: {nat})',

  'page.settings.tab.info.runtime': 'Runtime Info',
  'page.settings.tab.info.runtime.version': 'JVM Version',
  'page.settings.tab.info.runtime.vendor': 'Vendor',
  'page.settings.tab.info.runtime.runtime': 'Runtime',
  'page.settings.tab.info.runtime.heapMemory': 'Heap Memory Info',

  'page.settings.tab.info.btn': 'BTN Status',
  'page.settings.tab.info.btn.module': 'Module',
  'page.settings.tab.info.btn.enable': 'Enabled',
  'page.settings.tab.info.btn.disable': 'BTN module is not enabled',
  'page.settings.tab.info.btn.status': 'Status',
  'page.settings.tab.info.btn.status.success': 'Configuration file obtained successfully',
  'page.settings.tab.info.btn.status.fail': 'Failed to obtain configuration file',
  'page.settings.tab.info.btn.status.fail.tips':
    'Failed to obtain configuration, this may be a configuration problem, click to view the document',
  'page.settings.tab.info.btn.status.configUrl': 'Server Address',
  'page.settings.tab.info.btn.abilities': 'Ability List',
  'page.settings.tab.info.btn.abilities.enable': '{number} abilities enabled',
  'page.settings.tab.info.btn.abilities.tips':
    'BTN server provides a variety of abilities, here is the list of abilities currently provided by the server:',

  'page.settings.tab.info.btn.abilities.list.lastSuccess': 'Last Status',
  'page.settings.tab.info.btn.abilities.list.lastSuccess.success': 'Success',
  'page.settings.tab.info.btn.abilities.list.lastSuccess.failed': 'Failed',
  'page.settings.tab.info.btn.abilities.list.lastSuccessTime': 'Last Update Time',

  'page.settings.tab.info.restart': 'Restart PeerBanHelper',
  'page.settings.tab.info.restart.hint': 'Restart PeerBanHelper (hold Shift to stop instead)',
  'page.settings.tab.info.restart.confirm': 'Restart PeerBanHelper? Monitoring will pause briefly.',
  'page.settings.tab.info.restart.wait': 'Waiting for PeerBanHelper to restart…',
  'page.settings.tab.info.restart.timeout':
    'Restart timed out. Check whether PeerBanHelper is running.',
  'page.settings.tab.info.shutdown': 'Stop PeerBanHelper',
  'page.settings.tab.info.shutdown.confirm':
    'Stop PeerBanHelper? You will need to start it again manually on the host.',
  'page.settings.tab.info.shutdown.accepted':
    'Shutdown requested. Refresh this page after starting PeerBanHelper again.',
  'page.settings.tab.info.actionUnknown':
    'The request timed out but may have been accepted. Check the service status before trying again.',
  'page.settings.tab.info.actionFailed':
    'Request failed. Check the service status and supported actions.',

  'page.settings.tab.info.log.button': 'View Logs',
  'page.settings.tab.info.log.title': 'Logs',
  'page.settings.tab.info.log.enableAutoRefresh': 'Auto Refresh:',
  'page.settings.tab.info.log.hideThreads': 'Hide from threads:',
  'page.settings.tab.info.log.hideThreads.placeholder': 'Select a thread...',
  'page.settings.tab.info.log.showThread': 'Show Thread Name:',
  'page.settings.tab.info.log.autoScorll': 'Auto Scroll to Latest:',
  'page.settings.tab.info.log.showLevel': 'Show log level:',

  'page.settings.tab.info.downloadHeap':
    'Start downloading heap dump file, this will take some time'
}
