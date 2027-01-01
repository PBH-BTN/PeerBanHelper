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
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import static com.ghostchu.peerbanhelper.text.TextManager.tlUI;

@Component
@Slf4j
public class PeerRecordingServiceModule extends AbstractFeatureModule implements Reloadable, BatchMonitorFeatureModule {
    @Autowired
    private PeerRecordService peerRecordDao;
    @Autowired
    private TransactionTemplate transactionTemplate;

    private final PBHCache<CacheKey, PeerRecordServiceImpl.PeerRecordCachingEntire> diskWriteCache =
            new PBHCache<>(
                    ExternalSwitch.parseInt("pbh.module.peerRecordingServiceModule.diskWriteCache.size", 3500),
                    PeerRecordServiceImpl.PeerRecordCachingEntire::snapshot, this::batchFlushDatabase);

    private long dataRetentionTime;
    @Autowired
    private BackgroundTaskManager backgroundTaskManager;

    public void flush() {
        diskWriteCache.flushAll();
    }

    private void batchFlushDatabase(List<PeerRecordServiceImpl.PeerRecordCachingEntire> values) {
        transactionTemplate.executeWithoutResult(_ -> values.forEach(peerRecordDao::flushToDatabase));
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
                .forEach(peer -> record(downloader.getId(), new TorrentWrapper(torrent), new PeerWrapper(peer)));
    }

    void record(String downloader, TorrentWrapper torrent, PeerWrapper peer) {
        var address = peer.getAddress();
        var ip = address.getAddress().toCompressedString();
        peer.setAddress(address.snapshot());
        if (peer.getExtensions() != null) peer.setExtensions(new ArrayList<>(peer.getExtensions()));
        // The UPSERT tracks a single offset per IP, torrent and downloader, across ports.
        var key = new CacheKey(downloader, torrent.getHash(), ip);
        var observed = OffsetDateTime.now();
        while (diskWriteCache.compute(key,
                () -> new PeerRecordServiceImpl.PeerRecordCachingEntire(observed, downloader, torrent, peer, true),
                current -> {
                    if (observed.isBefore(current.getTimestamp())) return false;
                    var previous = current.getPeer();
                    if (current.isDirty() && (peer.getUploaded() < previous.getUploaded()
                            || peer.getDownloaded() < previous.getDownloaded())) return true;
                    if (!Objects.equals(current.getTorrent().getName(), torrent.getName())
                            || current.getTorrent().getSize() != torrent.getSize()
                            || current.getTorrent().isPrivateTorrent() != torrent.isPrivateTorrent()
                            || !previous.equals(peer)) {
                        current.setTimestamp(observed);
                        current.setTorrent(torrent);
                        current.setPeer(peer);
                        current.setDirty(true);
                    }
                    return false;
                })) {
            // Persist the previous peak before the SQL offset calculation sees a reset.
            try {
                diskWriteCache.flush(key);
            } catch (RuntimeException e) {
                log.warn("Unable to save previous counters for {}, retaining them for retry", key, e);
                return;
            }
        }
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
        diskWriteCache.start();
        reloadConfig();
        long dataCleanupInterval = getConfig().getLong("data-cleanup-interval", -1);
        long dataFlushInterval = getConfig().getLong("data-flush-interval", 20000);
        registerCleanupTask(this::cleanup, dataCleanupInterval, TimeUnit.MILLISECONDS);
        long timeout = ExternalSwitch.parseLong("pbh.module.peerRecordingServiceModule.diskWriteCache.timeout", 180000);
        registerScheduledTask(PBHCache.periodic(this::flush), 0, timeout > 0 ? Math.min(dataFlushInterval, timeout) : dataFlushInterval, TimeUnit.MILLISECONDS);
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

    private record CacheKey(String downloaderId, String torrentHash, String ip) {

    }
}
