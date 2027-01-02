package com.ghostchu.peerbanhelper;

import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

public enum ExternalSwitch {
    // 构建与发布
    BUILDMETA_MAVEN_VERSION("pbh.buildmeta.maven.version", new TranslationComponent(Lang.EXTERNAL_SWITCH_BUILDMETA_MAVEN_VERSION_DESCRIPTION)),
    BUILDMETA_GIT_BRANCH("pbh.buildmeta.git.branch", new TranslationComponent(Lang.EXTERNAL_SWITCH_BUILDMETA_GIT_BRANCH_DESCRIPTION)),
    RELEASE("pbh.release", new TranslationComponent(Lang.EXTERNAL_SWITCH_RELEASE_DESCRIPTION)),
    PKG_SYNOLOGY("pbh.pkg.synology", new TranslationComponent(Lang.EXTERNAL_SWITCH_PKG_SYNOLOGY_DESCRIPTION)),
    APP_V("pbh.app-v", new TranslationComponent(Lang.EXTERNAL_SWITCH_APP_V_DESCRIPTION)),

    // 启动、路径与运行模式
    USER_LOCALE("pbh.userLocale", new TranslationComponent(Lang.EXTERNAL_SWITCH_USER_LOCALE_DESCRIPTION)),
    API_TOKEN("pbh.apiToken", new TranslationComponent(Lang.EXTERNAL_SWITCH_API_TOKEN_DESCRIPTION)),
    SERVER_ADDRESS("pbh.serverAddress", new TranslationComponent(Lang.EXTERNAL_SWITCH_SERVER_ADDRESS_DESCRIPTION)),
    PORT("pbh.port", new TranslationComponent(Lang.EXTERNAL_SWITCH_PORT_DESCRIPTION)),
    LOG_LEVEL("pbh.log.level", new TranslationComponent(Lang.EXTERNAL_SWITCH_LOG_LEVEL_DESCRIPTION)),
    USE_PLATFORM_CONFIG_LOCATION("pbh.usePlatformConfigLocation", new TranslationComponent(Lang.EXTERNAL_SWITCH_USE_PLATFORM_CONFIG_LOCATION_DESCRIPTION)),
    DATA_DIR("pbh.datadir", new TranslationComponent(Lang.EXTERNAL_SWITCH_DATA_DIR_DESCRIPTION)),
    CONFIG_DIR("pbh.configdir", new TranslationComponent(Lang.EXTERNAL_SWITCH_CONFIG_DIR_DESCRIPTION)),
    LOGS_DIR("pbh.logsdir", new TranslationComponent(Lang.EXTERNAL_SWITCH_LOGS_DIR_DESCRIPTION)),
    NO_GUI("pbh.nogui", new TranslationComponent(Lang.EXTERNAL_SWITCH_NO_GUI_DESCRIPTION)),
    DEMO_MODE("pbh.demoMode", new TranslationComponent(Lang.EXTERNAL_SWITCH_DEMO_MODE_DESCRIPTION)),
    FORCE_BITNESS_CHECK_FAIL("pbh.forceBitnessCheckFail", new TranslationComponent(Lang.EXTERNAL_SWITCH_FORCE_BITNESS_CHECK_FAIL_DESCRIPTION)),

    // Sentry
    SENTRY_DSN("sentry.dsn", new TranslationComponent(Lang.EXTERNAL_SWITCH_SENTRY_DSN_DESCRIPTION)),
    SENTRY_SAMPLE_RATE("sentry.samplerate", new TranslationComponent(Lang.EXTERNAL_SWITCH_SENTRY_SAMPLE_RATE_DESCRIPTION)),
    SENTRY_PROFILES_SAMPLE_RATE("sentry.profilessamplerate", new TranslationComponent(Lang.EXTERNAL_SWITCH_SENTRY_PROFILES_SAMPLE_RATE_DESCRIPTION)),
    SENTRY_TRACES_SAMPLE_RATE("sentry.tracesamplerate", new TranslationComponent(Lang.EXTERNAL_SWITCH_SENTRY_TRACES_SAMPLE_RATE_DESCRIPTION)),
    SENTRY_PROFILE_SESSION_SAMPLE_RATE("sentry.profilesessionsamplerate", new TranslationComponent(Lang.EXTERNAL_SWITCH_SENTRY_PROFILE_SESSION_SAMPLE_RATE_DESCRIPTION)),

    // 扫描与封禁管线
    DIGEST_SESSION_SCHEDULE_ENERGY_MIN("pbh.digestSession.scheduleEnergy.min", new TranslationComponent(Lang.EXTERNAL_SWITCH_DIGEST_SESSION_SCHEDULE_ENERGY_MIN_DESCRIPTION)),
    DIGEST_SESSION_SCHEDULE_ENERGY_MAX("pbh.digestSession.scheduleEnergy.max", new TranslationComponent(Lang.EXTERNAL_SWITCH_DIGEST_SESSION_SCHEDULE_ENERGY_MAX_DESCRIPTION)),
    DIGEST_SESSION_DIGEST_ENERGY_COMPUTE_MIN("pbh.digestSession.digestEnergyCompute.min", new TranslationComponent(Lang.EXTERNAL_SWITCH_DIGEST_SESSION_DIGEST_ENERGY_COMPUTE_MIN_DESCRIPTION)),
    DIGEST_SESSION_DIGEST_ENERGY_COMPUTE_MAX("pbh.digestSession.digestEnergyCompute.max", new TranslationComponent(Lang.EXTERNAL_SWITCH_DIGEST_SESSION_DIGEST_ENERGY_COMPUTE_MAX_DESCRIPTION)),
    DUPLICATE_BAN_ALERT_THRESHOLD("pbh.duplicateBan.alertThreshold", new TranslationComponent(Lang.EXTERNAL_SWITCH_DUPLICATE_BAN_ALERT_THRESHOLD_DESCRIPTION)),

    // 数据库
    DATABASE_JSQLPARSER_THREAD_POOL_PARALLELISM("pbh.database.jsqlparser.thread-pool.parallelism", new TranslationComponent(Lang.EXTERNAL_SWITCH_DATABASE_JSQLPARSER_THREAD_POOL_PARALLELISM_DESCRIPTION)),
    DBNT_FLYWAY_VALIDATE_ON_MIGRATE("dbnt.flyway.validateOnMigrate", new TranslationComponent(Lang.EXTERNAL_SWITCH_DBNT_FLYWAY_VALIDATE_ON_MIGRATE_DESCRIPTION)),

    // 下载器
    DOWNLOADER_BYPASS_PROXY("pbh.downloader.bypassproxy", new TranslationComponent(Lang.EXTERNAL_SWITCH_DOWNLOADER_BYPASS_PROXY_DESCRIPTION)),
    DOWNLOADER_ABSTRACT_MAX_CONCURRENT_PEER_REQUEST_SLOTS("pbh.downloader.AbstractDownloader.maxConcurrentPeerRequestSlots", new TranslationComponent(Lang.EXTERNAL_SWITCH_DOWNLOADER_ABSTRACT_MAX_CONCURRENT_PEER_REQUEST_SLOTS_DESCRIPTION)),
    DOWNLOADER_BIGLYBT_MAX_CONCURRENT_PEER_REQUEST_SLOTS("pbh.downloader.BiglyBT.maxConcurrentPeerRequestSlots", new TranslationComponent(Lang.EXTERNAL_SWITCH_DOWNLOADER_BIGLYBT_MAX_CONCURRENT_PEER_REQUEST_SLOTS_DESCRIPTION)),
    DOWNLOADER_BITCOMET_FETCH_TORRENTS_LIMIT("pbh.bitcomet.fetchTorrentsLimit", new TranslationComponent(Lang.EXTERNAL_SWITCH_DOWNLOADER_BITCOMET_FETCH_TORRENTS_LIMIT_DESCRIPTION)),
    DOWNLOADER_BITCOMET_DO_VERSION_CHECK("pbh.downloader.bitcomet.doVersionCheck", new TranslationComponent(Lang.EXTERNAL_SWITCH_DOWNLOADER_BITCOMET_DO_VERSION_CHECK_DESCRIPTION)),
    DOWNLOADER_DELUGE_MAX_CONCURRENT_PEER_REQUEST_SLOTS("pbh.downloader.Deluge.maxConcurrentPeerRequestSlots", new TranslationComponent(Lang.EXTERNAL_SWITCH_DOWNLOADER_DELUGE_MAX_CONCURRENT_PEER_REQUEST_SLOTS_DESCRIPTION)),
    DOWNLOADER_QBITTORRENT_MAX_CONCURRENT_PEER_REQUEST_SLOTS("pbh.downloader.qBittorrent.maxConcurrentPeerRequestSlots", new TranslationComponent(Lang.EXTERNAL_SWITCH_DOWNLOADER_QBITTORRENT_MAX_CONCURRENT_PEER_REQUEST_SLOTS_DESCRIPTION)),
    DOWNLOADER_QBITTORRENT_BYPASS_VERSION_CHECK("pbh.downloader.qBittorrent.bypassVersionCheck", new TranslationComponent(Lang.EXTERNAL_SWITCH_DOWNLOADER_QBITTORRENT_BYPASS_VERSION_CHECK_DESCRIPTION)),
    DOWNLOADER_QBITTORRENT_DISABLE_SAME_IP_MULTI_CONNECTION("pbh.downloader.qbittorrent.disableSameIpMultiConnection", new TranslationComponent(Lang.EXTERNAL_SWITCH_DOWNLOADER_QBITTORRENT_DISABLE_SAME_IP_MULTI_CONNECTION_DESCRIPTION)),
    DOWNLOADER_QBITTORRENT_IGNORE_RANGE_BAN_IP_CONDITION("pbh.downloader.qBittorrent.ignoreRangeBanIpCondition", new TranslationComponent(Lang.EXTERNAL_SWITCH_DOWNLOADER_QBITTORRENT_IGNORE_RANGE_BAN_IP_CONDITION_DESCRIPTION)),
    DOWNLOADER_QBITTORRENT_ENABLE_RANGE_BAN_IP("pbh.downloader.qBittorrent.enableRangeBanIp", new TranslationComponent(Lang.EXTERNAL_SWITCH_DOWNLOADER_QBITTORRENT_ENABLE_RANGE_BAN_IP_DESCRIPTION)),
    DOWNLOADER_TRANSMISSION_RETIRED("pbh.downloader.transmission.retired", new TranslationComponent(Lang.EXTERNAL_SWITCH_DOWNLOADER_TRANSMISSION_RETIRED_DESCRIPTION)),

    // 规则与监控模块
    MODULE_EXTENSION_ANALYSE_CACHE_SIZE("pbh.module.extension-analyse-service-module.cache-size", new TranslationComponent(Lang.EXTERNAL_SWITCH_MODULE_EXTENSION_ANALYSE_CACHE_SIZE_DESCRIPTION)),
    MODULE_SESSION_ANALYSE_CACHE_SIZE("pbh.module.session-analyse-service-module.cache-size", new TranslationComponent(Lang.EXTERNAL_SWITCH_MODULE_SESSION_ANALYSE_CACHE_SIZE_DESCRIPTION)),
    MODULE_SWARM_TRACKING_CACHE_SIZE("pbh.module.swarm-tracking-module.cache-size", new TranslationComponent(Lang.EXTERNAL_SWITCH_MODULE_SWARM_TRACKING_CACHE_SIZE_DESCRIPTION)),
    MODULE_PEER_RECORDING_DISK_WRITE_CACHE_SIZE("pbh.module.peerRecordingServiceModule.diskWriteCache.size", new TranslationComponent(Lang.EXTERNAL_SWITCH_MODULE_PEER_RECORDING_DISK_WRITE_CACHE_SIZE_DESCRIPTION)),
    MODULE_PEER_RECORDING_DISK_WRITE_CACHE_TIMEOUT("pbh.module.peerRecordingServiceModule.diskWriteCache.timeout", new TranslationComponent(Lang.EXTERNAL_SWITCH_MODULE_PEER_RECORDING_DISK_WRITE_CACHE_TIMEOUT_DESCRIPTION)),
    MODULE_IDLE_CONNECTION_DOS_PROTECTION_IGNORE_IF_ANY_INTERESTED("pbh.module.idle-connection-dos-protection.ignore-if-any-interested", new TranslationComponent(Lang.EXTERNAL_SWITCH_MODULE_IDLE_CONNECTION_DOS_PROTECTION_IGNORE_IF_ANY_INTERESTED_DESCRIPTION)),
    MODULE_MATCH_CACHE_WEIGHT("pbh.moduleMatchCache.weight", new TranslationComponent(Lang.EXTERNAL_SWITCH_MODULE_MATCH_CACHE_WEIGHT_DESCRIPTION)),
    MODULE_MATCH_CACHE_TIMEOUT("pbh.modulematchcache.timeout", new TranslationComponent(Lang.EXTERNAL_SWITCH_MODULE_MATCH_CACHE_TIMEOUT_DESCRIPTION)),
    PCB_DISABLE_COMPLETED_EXCESSIVE("pbh.pcb.disable-completed-excessive", new TranslationComponent(Lang.EXTERNAL_SWITCH_PCB_DISABLE_COMPLETED_EXCESSIVE_DESCRIPTION)),
    EXPRESSION_RULE_DISABLE_SAFE_NETWORK_CHECK("pbh.please-disable-safe-network-environment-check-i-know-this-is-very-dangerous-and-i-may-lose-my-data-and-hacker-may-attack-me-via-this-endpoint-and-steal-my-data-or-destroy-my-computer-i-am-fully-responsible-for-this-action-and-i-will-not-blame-the-developer-for-any-loss", new TranslationComponent(Lang.EXTERNAL_SWITCH_EXPRESSION_RULE_DISABLE_SAFE_NETWORK_CHECK_DESCRIPTION)),

    // WebUI / HTTP
    WEB_FAIL2BAN_TIMEOUT("pbh.web.fail2ban.timeout", new TranslationComponent(Lang.EXTERNAL_SWITCH_WEB_FAIL2BAN_TIMEOUT_DESCRIPTION)),
    ALLOW_CORS("pbh.allowCors", new TranslationComponent(Lang.EXTERNAL_SWITCH_ALLOW_CORS_DESCRIPTION)),
    WEB_SECURITY_CHECK_BLOCK_SCANNER("pbh.web.securityCheck.blockScanner", new TranslationComponent(Lang.EXTERNAL_SWITCH_WEB_SECURITY_CHECK_BLOCK_SCANNER_DESCRIPTION)),
    WEB_REQUIRE_LOGIN("pbh.web.requireLogin", new TranslationComponent(Lang.EXTERNAL_SWITCH_WEB_REQUIRE_LOGIN_DESCRIPTION)),
    HTTP_LOGGING("pbh.http.logging", new TranslationComponent(Lang.EXTERNAL_SWITCH_HTTP_LOGGING_DESCRIPTION)),

    // 桌面 GUI
    GUI_MACOS_THEME("pbh.gui.macos-theme", new TranslationComponent(Lang.EXTERNAL_SWITCH_GUI_MACOS_THEME_DESCRIPTION)),
    GUI_THEME_LIGHT("pbh.gui.theme-light", new TranslationComponent(Lang.EXTERNAL_SWITCH_GUI_THEME_LIGHT_DESCRIPTION)),
    GUI_THEME_DARK("pbh.gui.theme-dark", new TranslationComponent(Lang.EXTERNAL_SWITCH_GUI_THEME_DARK_DESCRIPTION)),
    GUI_LOGS_MAX_SIZE("pbh.gui.logs.maxSize", new TranslationComponent(Lang.EXTERNAL_SWITCH_GUI_LOGS_MAX_SIZE_DESCRIPTION)),
    SWINGUI_WEBUI_TAB("pbh.swingui.webuiTab", new TranslationComponent(Lang.EXTERNAL_SWITCH_SWINGUI_WEBUI_TAB_DESCRIPTION)),
    GUI_SYSTEM_TRAY("pbh.gui.system-tray", new TranslationComponent(Lang.EXTERNAL_SWITCH_GUI_SYSTEM_TRAY_DESCRIPTION)),
    GUI_HIDE_TRAY_MESSAGE("pbh.gui.hide-tray-message", new TranslationComponent(Lang.EXTERNAL_SWITCH_GUI_HIDE_TRAY_MESSAGE_DESCRIPTION)),
    GUI_DEBUG_TOOLS("pbh.gui.debug-tools", new TranslationComponent(Lang.EXTERNAL_SWITCH_GUI_DEBUG_TOOLS_DESCRIPTION)),

    // 平台特性
    PLATFORM_ECOQOS_API("pbh.platform.ecoqos-api", new TranslationComponent(Lang.EXTERNAL_SWITCH_PLATFORM_ECOQOS_API_DESCRIPTION)),
    PLATFORM_MALWARE_SCANNER("pbh.platform.malware-scanner", new TranslationComponent(Lang.EXTERNAL_SWITCH_PLATFORM_MALWARE_SCANNER_DESCRIPTION)),

    // GeoIP / IPDB
    GEOIP_CACHE_TIMEOUT("pbh.geoIpCache.timeout", new TranslationComponent(Lang.EXTERNAL_SWITCH_GEOIP_CACHE_TIMEOUT_DESCRIPTION)),
    GEOIP_CACHE_SIZE("pbh.geoIpCache.size", new TranslationComponent(Lang.EXTERNAL_SWITCH_GEOIP_CACHE_SIZE_DESCRIPTION)),
    FORCE_DISABLE_IPDB("pbh.forceDisableIPDB", new TranslationComponent(Lang.EXTERNAL_SWITCH_FORCE_DISABLE_IPDB_DESCRIPTION)),

    // 日志与 P6Spy
    LOGGER_LOG_ENTRY_DEQUE_SIZE("pbh.logger.logEntryDeque.size", new TranslationComponent(Lang.EXTERNAL_SWITCH_LOGGER_LOG_ENTRY_DEQUE_SIZE_DESCRIPTION)),
    LOGGER_RING_DEQUE_SIZE("pbh.logger.ringDeque.size", new TranslationComponent(Lang.EXTERNAL_SWITCH_LOGGER_RING_DEQUE_SIZE_DESCRIPTION)),
    P6SPY_RING_QUEUE_SIZE("pbh.p6spy.ringqueue.size", new TranslationComponent(Lang.EXTERNAL_SWITCH_P6SPY_RING_QUEUE_SIZE_DESCRIPTION)),
    P6SPY_WRITE_RING_QUEUE_SIZE("pbh.p6spy.writeringqueue.size", new TranslationComponent(Lang.EXTERNAL_SWITCH_P6SPY_WRITE_RING_QUEUE_SIZE_DESCRIPTION)),
    P6SPY_ENABLE("pbh.p6spy.enable", new TranslationComponent(Lang.EXTERNAL_SWITCH_P6SPY_ENABLE_DESCRIPTION)),
    P6SPY_LOG_SQL_WITH_SENTRY("pbh.p6spy.logsqlwithsentry", new TranslationComponent(Lang.EXTERNAL_SWITCH_P6SPY_LOG_SQL_WITH_SENTRY_DESCRIPTION)),

    // NAT / AutoSTUN / 转发器
    AUTOSTUN_CHECK_DOCKER_BRIDGE("pbh.autostun.checkdockerbridge", new TranslationComponent(Lang.EXTERNAL_SWITCH_AUTOSTUN_CHECK_DOCKER_BRIDGE_DESCRIPTION)),
    BTSTUN_ALLOW_PUBLIC_IP_AS_DOWNLOADER_HOST("pbh.btstun.allowPublicIpAsDownloaderHost", new TranslationComponent(Lang.EXTERNAL_SWITCH_BTSTUN_ALLOW_PUBLIC_IP_AS_DOWNLOADER_HOST_DESCRIPTION)),
    BTSTUN_IPV6_SUPPORT("pbh.btstun.ipv6support", new TranslationComponent(Lang.EXTERNAL_SWITCH_BTSTUN_IPV6_SUPPORT_DESCRIPTION)),
    TCP_FORWARDER_IO_HANDLER_IO_URING("pbh.tcpforwarder.ioHandler.io_uring", new TranslationComponent(Lang.EXTERNAL_SWITCH_TCP_FORWARDER_IO_HANDLER_IO_URING_DESCRIPTION)),
    TCP_FORWARDER_IO_HANDLER_EPOLL("pbh.tcpforwarder.ioHandler.epoll", new TranslationComponent(Lang.EXTERNAL_SWITCH_TCP_FORWARDER_IO_HANDLER_EPOLL_DESCRIPTION)),
    TCP_FORWARDER_IO_HANDLER_KQUEUE("pbh.tcpforwarder.ioHandler.kqueue", new TranslationComponent(Lang.EXTERNAL_SWITCH_TCP_FORWARDER_IO_HANDLER_KQUEUE_DESCRIPTION)),
    TCP_FORWARDER_USE_FRIENDLY_ADDRESS_FOR_LOOPBACK("pbh.TCPForwarder.useFriendlyAddressForLoopback", new TranslationComponent(Lang.EXTERNAL_SWITCH_TCP_FORWARDER_USE_FRIENDLY_ADDRESS_FOR_LOOPBACK_DESCRIPTION)),
    STUN_TCP_TUNNEL_TEST_HOST("pbh.stunTcpTunnel.testHost", new TranslationComponent(Lang.EXTERNAL_SWITCH_STUN_TCP_TUNNEL_TEST_HOST_DESCRIPTION)),
    STUN_TCP_TUNNEL_MAX_KEEP_ALIVE_FAILURES("pbh.stunTcpTunnel.maxKeepAliveFailures", new TranslationComponent(Lang.EXTERNAL_SWITCH_STUN_TCP_TUNNEL_MAX_KEEP_ALIVE_FAILURES_DESCRIPTION));

    private final String key;
    private final @Nullable TranslationComponent description;

    ExternalSwitch(String key) {
        this(key, null);
    }

    ExternalSwitch(String key, @Nullable TranslationComponent description) {
        this.key = key;
        this.description = description;
    }

    public String getKey() {
        return key;
    }

    public @Nullable TranslationComponent getDescription() {
        return description;
    }

    public String parseString(@Nullable String def) {
        return parse(this.key, def);
    }

    public boolean parseBoolean(boolean def) {
        return parseBoolean(this.key, def);
    }

    public int parseInt(int def) {
        return parseInt(this.key, def);
    }

    public long parseLong(long def) {
        return parseLong(this.key, def);
    }

    public double parseDouble(double def) {
        return parseDouble(this.key, def);
    }

    public float parseFloat(float def) {
        return parseFloat(this.key, def);
    }

    public short parseShort(short def) {
        return parseShort(this.key, def);
    }

    public byte parseByte(byte def) {
        return parseByte(this.key, def);
    }

    public char parseChar(char def) {
        return parseChar(this.key, def);
    }

    public String parse() {
        return parse(this.key);
    }

    public boolean parseBoolean() {
        return parseBoolean(this.key);
    }

    public int parseInt() {
        return parseInt(this.key);
    }

    public long parseLong() {
        return parseLong(this.key);
    }

    public double parseDouble() {
        return parseDouble(this.key);
    }

    public float parseFloat() {
        return parseFloat(this.key);
    }

    public short parseShort() {
        return parseShort(this.key);
    }

    public byte parseByte() {
        return parseByte(this.key);
    }

    public char parseChar() {
        return parseChar(this.key);
    }

    public static String parse(String args, @Nullable String def) {
        var value = System.getProperty(args);
        if (value == null)
            value = System.getenv(args.replace(".", "_").replace("-", "_").toUpperCase(Locale.ROOT));
        if (value == null)
            return def;
        if (Main.getStartupArgs() != null) {
            for (var arg : Main.getStartupArgs()) {
                if (arg.startsWith(args + "=")) {
                    value = arg.substring(args.length() + 1);
                    break;
                }
            }
        }
        return value;
    }

    public static boolean parseBoolean(String args, boolean def) {
        var value = parse(args, null);
        if (value == null)
            return def;
        return Boolean.parseBoolean(value);
    }

    public static int parseInt(String args, int def) {
        var value = parse(args, null);
        if (value == null)
            return def;
        return Integer.parseInt(value);
    }

    public static long parseLong(String args, long def) {
        var value = parse(args, null);
        if (value == null)
            return def;
        return Long.parseLong(value);
    }

    public static double parseDouble(String args, double def) {
        var value = parse(args, null);
        if (value == null)
            return def;
        return Double.parseDouble(value);
    }

    public static float parseFloat(String args, float def) {
        var value = parse(args, null);
        if (value == null)
            return def;
        return Float.parseFloat(value);
    }

    public static short parseShort(String args, short def) {
        var value = parse(args, null);
        if (value == null)
            return def;
        return Short.parseShort(value);
    }

    public static byte parseByte(String args, byte def) {
        var value = parse(args, null);
        if (value == null)
            return def;
        return Byte.parseByte(value);
    }

    public static char parseChar(String args, char def) {
        var value = parse(args, null);
        if (value == null)
            return def;
        return value.charAt(0);
    }

    public static String parse(String args) {
        return parse(args, null);
    }

    public static boolean parseBoolean(String args) {
        return parseBoolean(args, false);
    }

    public static int parseInt(String args) {
        return parseInt(args, 0);
    }

    public static long parseLong(String args) {
        return parseLong(args, 0);
    }

    public static double parseDouble(String args) {
        return parseDouble(args, 0);
    }

    public static float parseFloat(String args) {
        return parseFloat(args, 0);
    }

    public static short parseShort(String args) {
        return parseShort(args, (short) 0);
    }

    public static byte parseByte(String args) {
        return parseByte(args, (byte) 0);
    }

    public static char parseChar(String args) {
        return parseChar(args, '\u0000');
    }
}
