package com.ghostchu.peerbanhelper;

import com.ghostchu.peerbanhelper.alert.AlertLevel;
import com.ghostchu.peerbanhelper.alert.AlertManager;
import com.ghostchu.peerbanhelper.btn.BtnNetwork;
import com.ghostchu.peerbanhelper.configuration.pf4j.PBHSpringPluginManager;
import com.ghostchu.peerbanhelper.databasent.DatabaseDriver;
import com.ghostchu.peerbanhelper.downloader.DownloaderManager;
import com.ghostchu.peerbanhelper.event.program.PBHServerStartedEvent;
import com.ghostchu.peerbanhelper.event.program.webserver.WebServerStartedEvent;
import com.ghostchu.peerbanhelper.exchange.ExchangeMap;
import com.ghostchu.peerbanhelper.gui.TaskbarState;
import com.ghostchu.peerbanhelper.module.FeatureModule;
import com.ghostchu.peerbanhelper.module.ModuleManagerImpl;
import com.ghostchu.peerbanhelper.module.impl.monitor.ActiveMonitoringModule;
import com.ghostchu.peerbanhelper.module.impl.monitor.PeerRecordingServiceModule;
import com.ghostchu.peerbanhelper.module.impl.monitor.PeerSessionTracker;
import com.ghostchu.peerbanhelper.module.impl.monitor.ExtensionAnalyseServiceModule;
import com.ghostchu.peerbanhelper.module.impl.monitor.SessionAnalyseServiceModule;
import com.ghostchu.peerbanhelper.module.impl.monitor.SwarmTrackingModule;
import com.ghostchu.peerbanhelper.module.impl.rule.*;
import com.ghostchu.peerbanhelper.module.impl.webapi.*;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.ghostchu.peerbanhelper.util.HTTPUtil;
import com.ghostchu.peerbanhelper.util.ipdb.IPDBManager;
import com.ghostchu.peerbanhelper.util.umami.UmamiHelper;
import com.ghostchu.peerbanhelper.web.JavalinWebContainer;
import com.ghostchu.simplereloadlib.ReloadResult;
import com.ghostchu.simplereloadlib.Reloadable;
import io.sentry.Sentry;
import lombok.Getter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.Nullable;
import org.slf4j.event.Level;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

@Slf4j
@Component
public class PeerBanHelper implements Reloadable {
    @Autowired
    @Getter
    private DownloaderManager downloaderManager;
    @Autowired
    @Getter
    private DownloaderServerImpl downloaderServer;
    @Getter
    private int httpdPort;
    @Autowired
    private ModuleManagerImpl moduleManager;
    @Autowired
    private PBHSpringPluginManager pluginManager;
    @Autowired
    private JavalinWebContainer webContainer;
    @Autowired
    private AlertManager alertManager;
    @Autowired
    private CrashManager crashManager;
    @Autowired
    private IPDBManager iPDBManager;
    @Autowired
    private UmamiHelper telemetry;
    @Autowired
    private DatabaseDriver databaseDriver;
    @Autowired(required = false)
    private BtnNetwork btnNetwork;
    @Getter
    @Autowired
    private HTTPUtil httpUtil;

    public PeerBanHelper() {
        reloadConfig();
    }

    private void reloadConfig() {
        this.httpdPort = ExternalSwitch.parseInt("pbh.port", Main.getMainConfig().getInt("server.http"));
    }

    @Override
    public ReloadResult reloadModule() throws Exception {
        reloadConfig();
        // 重新加载所有模块的启用状态
        moduleManager.reloadModuleStates();
        return Reloadable.super.reloadModule();
    }


    public void start() {
        loadPlatformFeatures();
        checkKnownCrashes();
        postCompatibilityCheck();
        Main.getReloadManager().register(this);
        registerModules();
        synchronized (pluginManager) {
            pluginManager.loadPlugins();
            pluginManager.startPlugins();
        }
        sendSnapshotAlert();
        downloaderServer.load();
        downloaderServer.loadBanListToMemory();
        Main.getGuiManager().taskbarControl().updateProgress(null, TaskbarState.OFF, 0.0f);
        crashManager.putRunningFlag();
        Main.getEventBus().post(new PBHServerStartedEvent());
        registerHttpServer();
        Main.getGuiManager().onPBHFullyStarted(this);
        if (webContainer.getToken() == null || webContainer.getToken().isBlank()) {
            for (int i = 0; i < 50; i++) {
                log.error(tlUI(Lang.PBH_OOBE_REQUIRED, "http://127.0.0.1:" + webContainer.getJavalin().port()));
            }
            Main.getGuiManager().openUrlInBrowser("http://127.0.0.1:" + webContainer.getJavalin().port());
        }
        runTestCode();
        telemetry.sendBootEvent();
        CommonUtil.getScheduler().scheduleWithFixedDelay(telemetry::sendHeartbeatEvent, 1, 1, TimeUnit.HOURS);
    }

    private void loadPlatformFeatures() {
        Thread.startVirtualThread(() -> {
            var platform = Main.getPlatform();
            if (platform == null) return;
            var ecoQosAPI = platform.getEcoQosAPI();
            if (ecoQosAPI != null && Main.getMainConfig().getBoolean("performance.windows-ecoqos-api")) {
                ecoQosAPI.apply();
            }
        });
    }

    private void checkKnownCrashes() {
        crashManager.checkCrashRecovery();
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (os.startsWith("win") && Main.getGuiManager().isGuiAvailable()) {
            // Fuck awt.dll, nobody care desktop users, told user to use JBR for patch that we really need.v
            var bean = ManagementFactory.getRuntimeMXBean();
            if (!bean.getVmVendor().contains("JetBrains")) {
                if (!alertManager.identifierAlertExistsIncludeRead("incompatibility-jre-windows-liberica")) {
                    alertManager.publishAlert(false, AlertLevel.WARN,
                            "incompatibility-jre-windows-liberica",
                            new TranslationComponent(Lang.JBR_REQUIRED_TITLE),
                            new TranslationComponent(Lang.JBR_REQUIRED_DESCRIPTION, bean.getVmVendor(), bean.getVmVersion()));
                    Main.getGuiManager().createDialog(Level.WARN, tlUI(new TranslationComponent(Lang.JBR_REQUIRED_TITLE)),
                            tlUI(new TranslationComponent(Lang.JBR_REQUIRED_DESCRIPTION, bean.getVmVendor(), bean.getVmVersion())),
                            () -> {
                            });
                }
            }
        }
    }

    private void postCompatibilityCheck() {
        if (ExternalSwitch.parseBoolean("pbh.forceBitnessCheckFail")) {
            ExchangeMap.UNSUPPORTED_PLATFORM = true;
            ExchangeMap.GUI_DISPLAY_FLAGS.add(new ExchangeMap.DisplayFlag("unsupported-platform", 10, tlUI(Lang.TITLE_INCOMPATIBLE_PLATFORM)));
            log.warn(tlUI(Lang.INCOMPATIBLE_BITNESS_LOG));
            if (!alertManager.identifierAlertExistsIncludeRead("incomaptible-bitness")) {
                alertManager.publishAlert(false, AlertLevel.WARN, "incomaptible-bitness", new TranslationComponent(Lang.INCOMPATIBLE_BITNESS_TITLE), new TranslationComponent(Lang.INCOMPATIBLE_BITNESS_DESCRIPTION));
                Main.getGuiManager().createNotification(Level.WARN, tlUI(Lang.INCOMPATIBLE_BITNESS_TITLE), tlUI(Lang.INCOMPATIBLE_BITNESS_DESCRIPTION));
            }
        }
        if (ExternalSwitch.parseBoolean("pbh.app-v")) {
            ExchangeMap.GUI_DISPLAY_FLAGS.add(new ExchangeMap.DisplayFlag("app-v", 10, tlUI(Lang.TITLE_APP_V_CONTAINER)));
        }
    }

    @SneakyThrows
    private void runTestCode() {
        if (!Main.getMeta().isSnapshotOrBeta()) {
            return;
        }
        ExchangeMap.GUI_DISPLAY_FLAGS.add(new ExchangeMap.DisplayFlag("debug-mode", 20, tlUI(Lang.GUI_TITLE_DEBUG)));


        //System.out.println("MTR Supported: " + Main.getPlatform().getMtrTool().isSupported(InetAddress.ofLiteral("58.216.33.162")));
        //var result = Main.getPlatform().getMtrTool().trace(InetAddress.ofLiteral("58.216.33.162"), MtrOptions.defaults());
        //System.out.println(result);
    }


    private void sendSnapshotAlert() {
        if (Main.getMeta().isSnapshotOrBeta()) {
            alertManager.publishAlert(false, AlertLevel.INFO, "unstable-alert", new TranslationComponent(Lang.ALERT_SNAPSHOT), new TranslationComponent(Lang.ALERT_SNAPSHOT_DESCRIPTION));
        } else {
            alertManager.markAlertAsRead("unstable-alert");
        }
    }


    public void shutdown() {
        // place some clean code here
        downloaderServer.close();
        synchronized (pluginManager) {
            try {
                pluginManager.stopPlugins();
            } catch (RuntimeException e) {
                log.warn("Unable to stop all plugins during shutdown", e);
                Sentry.captureException(e);
            }
            try {
                pluginManager.unloadPlugins();
            } catch (RuntimeException e) {
                log.warn("Unable to unload all plugins during shutdown", e);
                Sentry.captureException(e);
            }
        }
        moduleManager.unregisterHostModules();
        CommonUtil.getScheduler().shutdown();
        if (btnNetwork != null) {
            try {
                btnNetwork.close();
            } catch (Exception e) {
                log.warn("Unable to safe shutdown btnNetwork", e);
                Sentry.captureException(e);
            }
        }
        try {
            downloaderManager.close();
        } catch (Exception e) {
            log.warn("Unable to safe shutdown downloader manager", e);
            Sentry.captureException(e);
        }
        try {
            databaseDriver.close();
        } catch (Exception e) {
            log.warn("Unable to safe shutdown database driver", e);
            Sentry.captureException(e);
        }
        try {
            iPDBManager.close();
        } catch (Exception e) {
            log.warn("Unable to safe shutdown ipdb manager", e);
            Sentry.captureException(e);
        }
        Main.getReloadManager().unregister(this);
        log.info(tlUI(Lang.SHUTDOWN_DONE));
    }


    private void registerHttpServer() {
        webContainer.setSpaHandlerToReady();
        Main.getEventBus().post(new WebServerStartedEvent());
    }

    /**
     * 注册 Modules
     */
    private void registerModules() {
        log.info(tlUI(Lang.WAIT_FOR_MODULES_STARTUP));
        List<Class<? extends FeatureModule>> moduleClasses = new ArrayList<>();
        moduleClasses.add(PBHGeneralController.class);
        moduleClasses.add(IPBlackList.class);
        moduleClasses.add(PeerIdBlacklist.class);
        moduleClasses.add(ClientNameBlacklist.class);
        moduleClasses.add(ExpressionRule.class);
        moduleClasses.add(ProgressCheatBlocker.class);
        moduleClasses.add(MultiDialingBlocker.class);
        moduleClasses.add(AutoRangeBan.class);
        moduleClasses.add(BtnNetworkOnline.class);
        moduleClasses.add(BlockListController.class);
        moduleClasses.add(IPBlackRuleList.class);
        //moduleClasses.add(PTRBlacklist.class);
        moduleClasses.add(PBHBackgroundTaskController.class);
        moduleClasses.add(PBHMetricsController.class);
        moduleClasses.add(PBHBanController.class);
        moduleClasses.add(PBHMetadataController.class);
        moduleClasses.add(PBHDownloaderController.class);
        moduleClasses.add(RuleSubController.class);
        moduleClasses.add(PBHAuthenticateController.class);
        moduleClasses.add(ActiveMonitoringModule.class);
        moduleClasses.add(PBHPlusController.class);
        moduleClasses.add(PBHOOBEController.class);
        moduleClasses.add(PBHChartController.class);
        moduleClasses.add(PBHTorrentController.class);
        moduleClasses.add(PBHPeerController.class);
        moduleClasses.add(PBHAlertController.class);
        moduleClasses.add(PBHLogsController.class);
        moduleClasses.add(PBHPushController.class);
        moduleClasses.add(PBHLabController.class);
        moduleClasses.add(PBHEasterEggController.class);
        moduleClasses.add(PBHUtilitiesController.class);
        moduleClasses.add(PeerSessionTracker.class);
        moduleClasses.add(SwarmTrackingModule.class);
        // moduleClasses.add(MCPController.class);
        moduleClasses.add(PBHAutoStunController.class);
        moduleClasses.add(IdleConnectionDosProtection.class);
        moduleClasses.add(SessionAnalyseServiceModule.class);
        moduleClasses.add(ExtensionAnalyseServiceModule.class);
        moduleClasses.add(PeerRecordingServiceModule.class);
        moduleClasses.add(AntiVampire.class);
        moduleClasses.add(PBHPluginController.class);
        moduleClasses.add(PBHBtnController.class);
        moduleClasses.forEach(moduleClass -> moduleManager.register(moduleClass)); // 不要并行加载，会破坏依赖关系
    }

    @Deprecated(forRemoval = true)
    public IPDBManager.IPDBResponse queryIPDB(InetAddress address) {
        return iPDBManager.queryIPDB(address);
    }

    /**
     * Use @Autowired if available
     *
     * @return JavalinWebContainer
     */
    @Nullable
    public JavalinWebContainer getWebContainer() {
        return webContainer;
    }

}
