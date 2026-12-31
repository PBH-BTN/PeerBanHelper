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
import com.ghostchu.peerbanhelper.util.backgroundtask.BackgroundTaskManager;
import com.ghostchu.peerbanhelper.util.backgroundtask.FunctionalBackgroundTask;
import com.ghostchu.peerbanhelper.util.iocache.WriteBehindStore;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

@Component
@Slf4j
public class PeerRecordingServiceModule extends AbstractFeatureModule implements Reloadable, BatchMonitorFeatureModule {
    @Autowired
    private PeerRecordService peerRecordDao;
    @Autowired
    private TransactionTemplate transactionTemplate;

    private final Object storeLock = new Object();
    private volatile WriteBehindStore<CacheKey, PeerRecordServiceImpl.@NotNull PeerRecordCachingEntire> diskWriteCache = createStore();

    private WriteBehindStore<CacheKey, PeerRecordServiceImpl.@NotNull PeerRecordCachingEntire> createStore() {
        return WriteBehindStore.<CacheKey, PeerRecordServiceImpl.@NotNull PeerRecordCachingEntire>builder("PeerRecording")
                .maxCapacity(ExternalSwitch.parseInt("pbh.module.peerRecordingServiceModule.diskWriteCache.size", 3500))
                .expireAfterWriteMillis(ExternalSwitch.parseLong("pbh.module.peerRecordingServiceModule.diskWriteCache.timeout", 180000))
                .dirtyPredicate(PeerRecordServiceImpl.PeerRecordCachingEntire::isDirty)
                .clearDirty(entry -> entry.setDirty(false))
                .snapshotter(entry -> new PeerRecordServiceImpl.PeerRecordCachingEntire(
                        entry.getTimestamp(),
                        entry.getDownloader(),
                        entry.getTorrent(),
                        entry.getPeer(),
                        true
                ))
                .batchWriter(this::batchFlushDatabase)
                .build();
    }

    private WriteBehindStore<CacheKey, PeerRecordServiceImpl.@NotNull PeerRecordCachingEntire> getStore() {
        WriteBehindStore<CacheKey, PeerRecordServiceImpl.@NotNull PeerRecordCachingEntire> current = this.diskWriteCache;
        if (current == null || current.isClosed()) {
            synchronized (storeLock) {
                current = this.diskWriteCache;
                if (current == null || current.isClosed()) {
                    current = createStore();
                    this.diskWriteCache = current;
                }
            }
        }
        return current;
    }

    private long dataRetentionTime;
    @Autowired
    private BackgroundTaskManager backgroundTaskManager;

    public void flush() {
        WriteBehindStore<CacheKey, PeerRecordServiceImpl.@NotNull PeerRecordCachingEntire> current = this.diskWriteCache;
        if (current != null && !current.isClosed()) {
            current.flushAll();
        }
    }

    private void scheduledFlush() {
        try {
            flush();
        } catch (Throwable throwable) {
            log.error("Unable to flush peer recording cache", throwable);
            Sentry.captureException(throwable);
        }
    }

    private void batchFlushDatabase(List<PeerRecordServiceImpl.PeerRecordCachingEntire> entries) {
        if (entries.isEmpty()) {
            return;
        }
        peerRecordDao.batchFlushToDatabase(entries);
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
                    CacheKey cacheKey = new CacheKey(
                            downloader.getId(),
                            torrent.getHash(),
                            peer.getPeerAddress().getAddress().toCompressedString()
                    );
                    var current = new PeerRecordServiceImpl.PeerRecordCachingEntire(OffsetDateTime.now(),
                            downloader.getId(), new TorrentWrapper(torrent), new PeerWrapper(peer), true);
                    try {
                        var store = getStore();
                        var inCache = store.getOrLoad(cacheKey, () -> current);
                        if (!inCache.equals(current)) {
                            boolean counterReset = current.getPeer().getUploaded() < inCache.getPeer().getUploaded()
                                    || current.getPeer().getDownloaded() < inCache.getPeer().getDownloaded();
                            if (counterReset) {
                                try {
                                    store.flushKey(cacheKey);
                                } catch (Exception flushException) {
                                    log.warn("Failed to flush pre-reset peer recording sample for {}, retaining previous sample", cacheKey.ip(), flushException);
                                    return;
                                }
                            }
                            store.put(cacheKey, current);
                            if (counterReset) {
                                try {
                                    // Persist the post-reset low baseline immediately so subsequent
                                    // monotonic updates accumulate the full delta instead of overwriting.
                                    store.flushKey(cacheKey);
                                } catch (Exception flushException) {
                                    log.warn("Failed to flush post-reset baseline peer recording sample for {}", cacheKey.ip(), flushException);
                                }
                            }
                        }
                    } catch (ExecutionException e) {
                        log.error("Unable to execute the PeerRecordingService cache loading task", e);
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
        getStore();
        long dataCleanupInterval = getConfig().getLong("data-cleanup-interval", -1);
        long dataFlushInterval = getConfig().getLong("data-flush-interval", 20000);
        CommonUtil.getBgCleanupScheduler().scheduleWithFixedDelay(this::cleanup, 0, dataCleanupInterval, TimeUnit.MILLISECONDS);
        registerScheduledTask(this::scheduledFlush, 0, dataFlushInterval, TimeUnit.MILLISECONDS);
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
            synchronized (storeLock) {
                WriteBehindStore<CacheKey, PeerRecordServiceImpl.@NotNull PeerRecordCachingEntire> current = this.diskWriteCache;
                if (current != null) {
                    current.close();
                }
            }
        } catch (Exception e) {
            log.warn("Unable to close peer recording cache instance", e);
        }
    }

    private record CacheKey(String downloaderId, String torrentHash, String ip) {

    }
}
