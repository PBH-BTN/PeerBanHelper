package com.ghostchu.peerbanhelper.module.impl.monitor;

import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.service.PeerRecordService;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerRecordServiceImpl;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.AbstractFeatureModule;
import com.ghostchu.peerbanhelper.module.BatchMonitorFeatureModule;
import com.ghostchu.peerbanhelper.text.Lang;
import com.ghostchu.peerbanhelper.text.TranslationComponent;
import com.ghostchu.peerbanhelper.util.CommonUtil;
import com.ghostchu.peerbanhelper.util.Pair;
import com.ghostchu.peerbanhelper.util.backgroundtask.BackgroundTaskManager;
import com.ghostchu.peerbanhelper.util.backgroundtask.FunctionalBackgroundTask;
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
import com.ghostchu.peerbanhelper.wrapper.PeerWrapper;
import com.ghostchu.peerbanhelper.wrapper.TorrentWrapper;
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
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

@Component
@Slf4j
public class PeerRecordingServiceModule extends AbstractFeatureModule implements Reloadable, BatchMonitorFeatureModule {
    @Autowired
    private PeerRecordService peerRecordDao;
    @Autowired
    private TransactionTemplate transactionTemplate;

    private record Sample(PeerRecordServiceImpl.PeerRecordCachingEntire record, boolean baseline) {
    }

    private final PBHCache<CacheKey, Sample> diskWriteCache = new PBHCache<>(
            ExternalSwitch.parseInt("pbh.module.peerRecordingServiceModule.diskWriteCache.size", 3500),
            ExternalSwitch.parseLong("pbh.module.peerRecordingServiceModule.diskWriteCache.timeout", 180000),
            null,
            false,
            false,
            false,
            this::batchFlushDatabase
    );

    private long dataRetentionTime;
    @Autowired
    private BackgroundTaskManager backgroundTaskManager;

    public void flush() {
        diskWriteCache.flushAll();
    }

    private void backFlushDatabase0(PeerRecordServiceImpl.PeerRecordCachingEntire value) {
        peerRecordDao.flushToDatabase(value);
    }

    private void batchFlushDatabase(Stream<Pair<CacheKey, Sample>> stream) {
        var dirty = stream.map(Pair::getRight).map(Sample::record)
                .filter(PeerRecordServiceImpl.PeerRecordCachingEntire::isDirty)
                .toList();
        if (dirty.isEmpty()) return;
        try {
            transactionTemplate.execute(_ -> {
                dirty.forEach(this::backFlushDatabase0);
                return null;
            });
        } catch (Throwable t) {
            dirty.forEach(entry -> entry.setDirty(true));
            throw t;
        }
    }


    @Override
    public boolean isConfigurable() {
        return true;
    }

    @Override
    public void onPeersRetrieved(@NotNull Downloader downloader, Torrent torrent, List<? extends Peer> peers, @NotNull PipelineTask<?> task) {
        task.setComment(true, "Update Peers into diskWriteCache, and flush to disk if needed.");
        peers.stream().filter(peer -> {
                    var clientName = peer.getClientName();
                    var peerId = peer.getPeerId();
                    if (clientName != null && !clientName.isBlank()) {
                        return true;
                    }
                    if (peerId != null && !peerId.isBlank()) {
                        return true;
                    }
                    return !peer.isHandshaking();
                })
                .forEach(peer -> {
                    TorrentWrapper torrentWrapper = new TorrentWrapper(torrent);
                    PeerWrapper peerWrapper = new PeerWrapper(peer);
                    var address = peerWrapper.getAddress();
                    CacheKey cacheKey = new CacheKey(downloader.getId(), torrentWrapper.getHash(), address.getIp(), address.getPort());
                    var previous = diskWriteCache.getIfPresent(cacheKey);
                    var sample = new PeerRecordServiceImpl.PeerRecordCachingEntire(
                            OffsetDateTime.now(), downloader.getId(), torrentWrapper, peerWrapper, true);
                    boolean reset = previous != null && (peerWrapper.getUploaded() < previous.record().getPeer().getUploaded()
                            || peerWrapper.getDownloaded() < previous.record().getPeer().getDownloaded());
                    // The first sample after a cache miss may be below the persisted counters.
                    // Preserve it and both sides of later resets, coalescing ordinary increases.
                    var next = new Sample(sample, previous == null || reset);
                    if (previous != null && (reset || previous.baseline())) {
                        // A flush must not see the replacement after it has already drained the queue.
                        diskWriteCache.withFlushLock(() -> {
                            diskWriteCache.invalidate(cacheKey);
                            diskWriteCache.put(cacheKey, next);
                        });
                    } else {
                        diskWriteCache.put(cacheKey, next);
                    }
                });
    }

    @Override
    public @NotNull String getName() {
        return "Peer Recording Service";
    }

    @Override
    public @NotNull String getConfigName() {
        return "peer-analyse-service.peer-recording";
    }

    @Override
    public void onEnable() {
        reloadConfig();
        long dataCleanupInterval = getConfig().getLong("data-cleanup-interval", -1);
        long dataFlushInterval = getConfig().getLong("data-flush-interval", 20000);
        CommonUtil.getBgCleanupScheduler().scheduleWithFixedDelay(this::cleanup, 0, dataCleanupInterval, TimeUnit.MILLISECONDS);
        registerScheduledTask(this::flushScheduled, 0, dataFlushInterval, TimeUnit.MILLISECONDS);
    }

    private void flushScheduled() {
        try {
            flush();
        } catch (Throwable throwable) {
            log.error("Failed to flush peer recording data", throwable);
            Sentry.captureException(throwable);
        }
    }

    @Override
    public ReloadResult reloadModule() throws Exception {
        reloadConfig();
        return Reloadable.super.reloadModule();
    }

    private void reloadConfig() {
        this.dataRetentionTime = getConfig().getLong("data-retention-time", -1);
    }


    private void cleanup() {
        try {
            if (dataRetentionTime <= 0) {
                return;
            }
            backgroundTaskManager.addTaskAsync(new FunctionalBackgroundTask(
                    new TranslationComponent(Lang.MODULE_PEER_RECORDING_DELETING_EXPIRED_DATA),
                    (_, _) -> {
                        log.info(tlUI(Lang.PEER_RECORDING_SERVICE_CLEANING_UP));
                        OffsetDateTime beforeAt = OffsetDateTime.now().minus(dataRetentionTime, ChronoUnit.MILLIS);
                        long deleted = peerRecordDao.cleanup(beforeAt);
                        log.info(tlUI(Lang.PEER_RECORDING_SERVICE_CLEANED_UP, deleted));
                    }
            )).join();
        } catch (Throwable throwable) {
            log.error("Unable to complete scheduled tasks", throwable);
            Sentry.captureException(throwable);
        }
    }

    @Override
    public void onDisable() {
        try {
            diskWriteCache.close();
        } catch (Exception e) {
            log.warn("Unable to close peer recording cache instance", e);
        }
    }

    private record CacheKey(String downloaderId, String torrentHash, String ip, int port) {

    }
}
