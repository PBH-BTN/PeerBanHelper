package com.ghostchu.peerbanhelper.module.impl.monitor;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionExtensionsService;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionExtensionsTrackService;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionExtensionsTrackEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.BatchMonitorFeatureModule;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.ghostchu.peerbanhelper.util.TimeUtil;
import com.ghostchu.peerbanhelper.util.backgroundtask.BackgroundTaskManager;
import com.ghostchu.peerbanhelper.util.backgroundtask.FunctionalBackgroundTask;
import com.ghostchu.simplereloadlib.ReloadResult;
import com.ghostchu.simplereloadlib.Reloadable;
import io.sentry.Sentry;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class ExtensionAnalyseServiceModule extends AbstractFeatureModule implements Reloadable, BatchMonitorFeatureModule {
    @Autowired
    private PeerConnectionExtensionsTrackService connectionExtensionsTrackDao;
    @Autowired
    private PeerConnectionExtensionsService connectionExtensionsDao;
    @Autowired
    private TransactionTemplate transactionTemplate;
    private long cleanupInterval;
    private long dataRetentionTime;
    private long dataFlushInterval;
    @Autowired
    private BackgroundTaskManager backgroundTaskManager;
    private ScheduledFuture<?> schedFuture;

    public ExtensionAnalyseServiceModule() {
    }

    ExtensionAnalyseServiceModule(
            PeerConnectionExtensionsTrackService connectionExtensionsTrackDao,
            PeerConnectionExtensionsService connectionExtensionsDao,
            TransactionTemplate transactionTemplate
    ) {
        this.connectionExtensionsTrackDao = connectionExtensionsTrackDao;
        this.connectionExtensionsDao = connectionExtensionsDao;
        this.transactionTemplate = transactionTemplate;
    }

    @Override
    public boolean isConfigurable() {
        return true;
    }

    @Override
    public void onPeersRetrieved(@NotNull Downloader downloader, Torrent torrent, List<? extends Peer> peers, @NotNull PipelineTask<?> task) {
        List<? extends Peer> supportedPeers = peers.stream()
                .filter(p -> !p.isHandshaking() && p.getExtensions() != null && !p.getExtensions().isEmpty())
                .toList();
        if (supportedPeers.isEmpty()) {
            return;
        }
        try {
            task.setComment(true, "Sync Peers extensions data with DB, flush to disk if needed.");
            connectionExtensionsTrackDao.syncPeers(downloader, torrent, supportedPeers);
        } catch (ExecutionException e) {
            log.warn("Failed to record torrent peers for extension analyse", e);
            Sentry.captureException(e);
        }
    }

    @Override
    public @NotNull String getName() {
        return "Extension Analyse Service";
    }

    @Override
    public @NotNull String getConfigName() {
        return "peer-analyse-service.extension-analyse";
    }

    @Override
    public void onEnable() {
        reloadConfig();
        this.cleanupInterval = getConfig().getLong("cleanup-interval");
        this.dataFlushInterval = getConfig().getLong("data-flush-interval");
        this.schedFuture = CommonUtil.getBgCleanupScheduler().scheduleWithFixedDelay(this::cleanup, 0, this.cleanupInterval, TimeUnit.MILLISECONDS);
        registerScheduledTask(this::flushDataScheduled, 0, this.dataFlushInterval, TimeUnit.MILLISECONDS);
        Main.getReloadManager().register(this);
    }

    private void flushDataScheduled() {
        try {
            flushData();
        } catch (Throwable throwable) {
            log.error("Failed to flush extension analyse data", throwable);
            Sentry.captureException(throwable);
        }
    }

    void flushData() {
        connectionExtensionsTrackDao.withFlushLock(() ->
                flushDataLocked(TimeUtil.getStartOfToday(System.currentTimeMillis())));
    }

    void flushDataLocked(@NotNull OffsetDateTime startOfToday) {
        connectionExtensionsTrackDao.flushAll();
        flushSessions(new LambdaQueryWrapper<PeerConnectionExtensionsTrackEntity>()
                .ne(PeerConnectionExtensionsTrackEntity::getTimeframeAt, startOfToday), true, true);
        connectionExtensionsTrackDao.discardCacheExcept(startOfToday);
        flushSessions(new LambdaQueryWrapper<PeerConnectionExtensionsTrackEntity>()
                .eq(PeerConnectionExtensionsTrackEntity::getTimeframeAt, startOfToday), true, false);
    }

    private void flushSessions(LambdaQueryWrapper<PeerConnectionExtensionsTrackEntity> query, boolean overwrite, boolean deleteAfterFlush) {
        transactionTemplate.executeWithoutResult(_ -> {
            var sessions = connectionExtensionsTrackDao.list(query);
            if (sessions.isEmpty()) {
                return;
            }
            connectionExtensionsDao.saveAggregating(connectionExtensionsDao.aggregating(sessions), overwrite);
            if (deleteAfterFlush) {
                connectionExtensionsTrackDao.deleteEntries(sessions);
            }
        });
    }

    private void cleanup() {
        try {
            backgroundTaskManager.addTaskAsync(new FunctionalBackgroundTask(
                    new TranslationComponent(Lang.MODULE_PEER_ANALYSING_DELETING_EXPIRED_DATA),
                    (_, _) -> connectionExtensionsDao.removeOutdatedData(OffsetDateTime.now().minus(this.dataRetentionTime, ChronoUnit.MILLIS))
            )).join();
        } catch (Throwable throwable) {
            log.error("Failed to clean up expired extension analyse data", throwable);
            Sentry.captureException(throwable);
        }
    }

    @Override
    public ReloadResult reloadModule() throws Exception {
        reloadConfig();
        return Reloadable.super.reloadModule();
    }

    private void reloadConfig() {
        this.dataRetentionTime = getConfig().getLong("data-retention-time");
    }

    @Override
    public void onDisable() {
        try {
            flushData();
        } catch (Throwable throwable) {
            log.error("Failed to flush extension analyse data on disable", throwable);
            Sentry.captureException(throwable);
        } finally {
            if (schedFuture != null) {
                schedFuture.cancel(false);
            }
        }
    }
}
