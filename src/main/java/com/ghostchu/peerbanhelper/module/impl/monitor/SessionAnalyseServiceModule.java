package com.ghostchu.peerbanhelper.module.impl.monitor;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionMetricsService;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionMetricsTrackService;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionMetricsTrackEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.BatchMonitorFeatureModule;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.CommonUtil;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

@Slf4j
@Component
public class SessionAnalyseServiceModule extends AbstractFeatureModule implements Reloadable, BatchMonitorFeatureModule {
    private static final int FLUSH_BATCH_SIZE = 2000;
    private final ReentrantLock flushProcessLock = new ReentrantLock();
    @Autowired
    private PeerConnectionMetricsTrackService connectionMetricsTrackDao;
    @Autowired
    private PeerConnectionMetricsService connectionMetricDao;
    @Autowired
    private TransactionTemplate transactionTemplate;
    private long cleanupInterval;
    private long dataRetentionTime;
    private long dataFlushInterval;
    @Autowired
    private BackgroundTaskManager backgroundTaskManager;

    public SessionAnalyseServiceModule() {
    }

    SessionAnalyseServiceModule(
            PeerConnectionMetricsTrackService connectionMetricsTrackDao,
            PeerConnectionMetricsService connectionMetricDao,
            TransactionTemplate transactionTemplate
    ) {
        this.connectionMetricsTrackDao = connectionMetricsTrackDao;
        this.connectionMetricDao = connectionMetricDao;
        this.transactionTemplate = transactionTemplate;
    }

    @Override
    public boolean isConfigurable() {
        return true;
    }

    @Override
    public void onPeersRetrieved(@NotNull Downloader downloader, Torrent torrent, List<? extends Peer> peers, @NotNull PipelineTask<?> task) {
        try {
            task.setComment(true, "Sync Peers data with DB, flush to disk if needed.");
            connectionMetricsTrackDao.syncPeers(downloader, torrent, peers);
        } catch (ExecutionException e) {
            log.warn("Failed to record torrent peers for session analyse", e);
            Sentry.captureException(e);
        }
    }

    @Override
    public @NotNull String getName() {
        return "Session Analyse Service";
    }

    @Override
    public @NotNull String getConfigName() {
        return "peer-analyse-service.session-analyse";
    }

    @Override
    public void onEnable() {
        reloadConfig();
        this.cleanupInterval = getConfig().getLong("cleanup-interval");
        this.dataFlushInterval = getConfig().getLong("data-flush-interval");
        CommonUtil.getBgCleanupScheduler().scheduleWithFixedDelay(this::cleanup, 0, this.cleanupInterval, TimeUnit.MILLISECONDS);
        registerScheduledTask(this::flushDataScheduled, 0, this.dataFlushInterval, TimeUnit.MILLISECONDS);
        Main.getReloadManager().register(this);
    }

    private void flushDataScheduled() {
        try {
            flushData();
        } catch (Throwable throwable) {
            log.error("Failed to flush session analyse data", throwable);
            Sentry.captureException(throwable);
        }
    }

    void flushData() {
        flushProcessLock.lock();
        try {
            connectionMetricsTrackDao.withFlushLock(() -> {
                connectionMetricsTrackDao.flushAll();
                flushSessions(FLUSH_BATCH_SIZE);
            });
        } finally {
            flushProcessLock.unlock();
        }
    }

    void flushSessions(int batchSize) {
        var latest = connectionMetricsTrackDao.getOne(
                new LambdaQueryWrapper<PeerConnectionMetricsTrackEntity>()
                        .select(PeerConnectionMetricsTrackEntity::getId)
                        .orderByDesc(PeerConnectionMetricsTrackEntity::getId)
                        .last("LIMIT 1")
        );
        if (latest == null || latest.getId() == null) {
            return;
        }
        long maxId = latest.getId();
        long lastId = 0L;
        while (lastId < maxId) {
            long currentLastId = lastId;
            Long nextLastId = transactionTemplate.execute(_ -> {
                var sessions = connectionMetricsTrackDao.list(
                        new LambdaQueryWrapper<PeerConnectionMetricsTrackEntity>()
                                .gt(PeerConnectionMetricsTrackEntity::getId, currentLastId)
                                .le(PeerConnectionMetricsTrackEntity::getId, maxId)
                                .orderByAsc(PeerConnectionMetricsTrackEntity::getId)
                                .last("LIMIT " + batchSize)
                );
                if (sessions.isEmpty()) {
                    return null;
                }
                connectionMetricDao.saveAggregating(connectionMetricDao.aggregating(sessions), false);
                connectionMetricsTrackDao.deleteEntries(sessions); // Avoid batchDelete, see #1518
                return sessions.getLast().getId();
            });
            if (nextLastId == null || nextLastId <= lastId) {
                break;
            }
            lastId = nextLastId;
        }
    }

    private void cleanup() {
        backgroundTaskManager.addTaskAsync(new FunctionalBackgroundTask(
                new TranslationComponent(Lang.MODULE_PEER_ANALYSING_DELETING_EXPIRED_DATA),
                (_, _) -> connectionMetricDao.removeOutdatedData(OffsetDateTime.now().minus(this.dataRetentionTime, ChronoUnit.MILLIS))
        )).join();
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
        flushData();
        try {
            connectionMetricsTrackDao.closeCache();
        } catch (Exception e) {
            log.warn("Unable to close session analyse cache instance", e);
        }
    }


}
