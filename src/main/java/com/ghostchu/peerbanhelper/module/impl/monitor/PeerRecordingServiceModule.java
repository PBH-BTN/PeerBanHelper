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
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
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

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

@Component
@Slf4j
public class PeerRecordingServiceModule extends AbstractFeatureModule implements Reloadable, BatchMonitorFeatureModule {
    @Autowired
    private PeerRecordService peerRecordDao;
    @Autowired
    private TransactionTemplate transactionTemplate;

    private final long diskWriteCacheTimeoutMs = ExternalSwitch.parseLong("pbh.module.peerRecordingServiceModule.diskWriteCache.timeout", 180000);
    private final PBHCache<CacheKey, PeerRecordServiceImpl.@NotNull PeerRecordCachingEntire> diskWriteCache = PBHCache
            .<CacheKey, PeerRecordServiceImpl.PeerRecordCachingEntire>builder()
            .name("peer-recording")
            .maxSize(ExternalSwitch.parseInt("pbh.module.peerRecordingServiceModule.diskWriteCache.size", 3500))
            .expireAfterAccess(Duration.ofMillis(diskWriteCacheTimeoutMs))
            .flushInterval(null)
            .softCleanValues(true)
            .valueFlusher(this::batchFlushDatabase)
            .build();

    private long dataRetentionTime;
    @Autowired
    private BackgroundTaskManager backgroundTaskManager;

    public void flush() {
        diskWriteCache.flushAll();
    }

    private void backFlushDatabase0(PeerRecordServiceImpl.PeerRecordCachingEntire value) {
        peerRecordDao.flushToDatabase(value);
    }

    private void batchFlushDatabase(List<PeerRecordServiceImpl.PeerRecordCachingEntire> entries) {
        if (entries.isEmpty()) return;
        transactionTemplate.execute(_ -> {
            entries.forEach(this::backFlushDatabase0);
            return null;
        });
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
                    CacheKey cacheKey = new CacheKey(downloader.getId(), torrentWrapper.getHash(), peer.getPeerAddress());
                    OffsetDateTime now = OffsetDateTime.now();
                    diskWriteCache.updateIf(cacheKey, _ -> new PeerRecordServiceImpl.PeerRecordCachingEntire(
                            now, downloader.getId(), torrentWrapper, peerWrapper, true), inCache -> {
                        boolean torrentChanged = !java.util.Objects.equals(inCache.getTorrent().getName(), torrentWrapper.getName())
                                || inCache.getTorrent().getSize() != torrentWrapper.getSize()
                                || inCache.getTorrent().isPrivateTorrent() != torrentWrapper.isPrivateTorrent();
                        boolean peerChanged = !java.util.Objects.equals(inCache.getPeer(), peerWrapper);
                        boolean maxAgeReached = inCache.getTimestamp() == null
                                || Duration.between(inCache.getTimestamp(), now).toMillis() >= diskWriteCacheTimeoutMs;
                        if (torrentChanged || peerChanged || maxAgeReached) {
                            inCache.setTimestamp(now);
                            inCache.setTorrent(torrentWrapper);
                            inCache.setPeer(peerWrapper);
                            inCache.setDirty(true);
                            return true;
                        }
                        return false;
                    });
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
        diskWriteCache.reopen();
        long dataCleanupInterval = getConfig().getLong("data-cleanup-interval", -1);
        long dataFlushInterval = getConfig().getLong("data-flush-interval", 20000);
        CommonUtil.getBgCleanupScheduler().scheduleWithFixedDelay(this::cleanup, 0, dataCleanupInterval, TimeUnit.MILLISECONDS);
        registerScheduledTask(this::flushScheduled, 0, dataFlushInterval, TimeUnit.MILLISECONDS);
    }

    private void flushScheduled() {
        try {
            flush();
        } catch (Throwable t) {
            log.error("Failed to flush peer recording cache", t);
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

    private record CacheKey(String downloaderId, String torrentHash, PeerAddress peerAddress) {

    }
}
