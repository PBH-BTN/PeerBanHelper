package com.ghostchu.peerbanhelper.databasent.service.impl.common;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.Main;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.mapper.java.TrackedSwarmMapper;
import com.ghostchu.peerbanhelper.databasent.service.TrackedSwarmService;
import com.ghostchu.peerbanhelper.databasent.table.tmp.TrackedSwarmEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.util.Pair;
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
import com.ghostchu.peerbanhelper.util.query.Pageable;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

@Component
@Slf4j
public class TrackedSwarmServiceImpl extends AbstractCommonService<TrackedSwarmMapper, TrackedSwarmEntity> implements TrackedSwarmService {
    private static final Duration LAST_TIME_SEEN_REFRESH_INTERVAL = Duration.ofHours(1);
    @Autowired
    private TransactionTemplate transactionTemplate;
    private final AtomicLong purgedCount = new AtomicLong(0);
    private final PBHCache<@NotNull CacheKey, @NotNull TrackedSwarmEntity> cache = new PBHCache<>(
            ExternalSwitch.parseInt("pbh.module.swarm-tracking-module.cache-size", 4000),
            null,
            3 * 60 * 1000L,
            false,
            false,
            true,
            this::batchFlushDatabase
    );

    public TrackedSwarmServiceImpl(@NotNull TransactionTemplate transactionTemplate) {
        super(transactionTemplate);
    }


    @Override
    public @NotNull Page<TrackedSwarmEntity> getPendingSubmitTrackedPeers(@NotNull Pageable pageable, long idAfterThan) {
        return baseMapper.selectPage(pageable.toPage(), new LambdaQueryWrapper<TrackedSwarmEntity>().gt(TrackedSwarmEntity::getId, idAfterThan).orderByAsc(TrackedSwarmEntity::getId));
    }

    @Override
    public void syncPeers(@NotNull Downloader downloader, @NotNull Torrent torrent, @NotNull Peer peer) throws ExecutionException {
        CacheKey cacheKey = new CacheKey(
                peer.getPeerAddress().getAddress().toCompressedString(),
                peer.getPeerAddress().getPort(),
                torrent.getHash(),
                downloader.getId()
        );
        TrackedSwarmEntity cachedEntity = cache.get(cacheKey, () -> {

            TrackedSwarmEntity lastData = baseMapper.selectOne(new LambdaQueryWrapper<TrackedSwarmEntity>()
                    .eq(TrackedSwarmEntity::getIp, InetAddress.getByName(cacheKey.ip))
                    .eq(TrackedSwarmEntity::getPort, cacheKey.port)
                    .eq(TrackedSwarmEntity::getInfoHash, cacheKey.infoHash)
                    .eq(TrackedSwarmEntity::getDownloader, cacheKey.downloader)
                    .orderByDesc(TrackedSwarmEntity::getId)
                    .last("LIMIT 1")
            );

            if (lastData != null) {
                lastData.setLastTimeSeen(OffsetDateTime.now().truncatedTo(ChronoUnit.MILLIS));
                return lastData;
            }

            OffsetDateTime createdAt = OffsetDateTime.now().truncatedTo(ChronoUnit.MILLIS);
            var entity = new TrackedSwarmEntity(
                    null,
                    peer.getPeerAddress().getAddress().toInetAddress(),
                    peer.getPeerAddress().getPort(),
                    torrent.getHash(),
                    torrent.isPrivate(),
                    torrent.getSize(),
                    downloader.getId(),
                    torrent.getProgress(),
                    peer.getPeerId(),
                    peer.getClientName(),
                    peer.getProgress(),
                    0,
                    0,
                    peer.getUploadSpeed(),
                    0,
                    0,
                    peer.getDownloadSpeed(),
                    peer.getFlags() == null ? "" : peer.getFlags().getLtStdString(),
                    createdAt,
                    createdAt,
                    peer.getDownloadSpeed(),
                    peer.getUploadSpeed(),
                    peer.getExtensions()
            );
            entity.setDirty(true);
            return entity;
        });
        long newDownloaded = peer.getDownloaded() >= cachedEntity.getDownloadedOffset()
                ? peer.getDownloaded() - cachedEntity.getDownloadedOffset()
                : peer.getDownloaded();
        long newUploaded = peer.getUploaded() >= cachedEntity.getUploadedOffset()
                ? peer.getUploaded() - cachedEntity.getUploadedOffset()
                : peer.getUploaded();
        cachedEntity.setDownloaded(cachedEntity.getDownloaded() + newDownloaded);
        cachedEntity.setUploaded(cachedEntity.getUploaded() + newUploaded);
        cachedEntity.setDownloadedOffset(peer.getDownloaded());
        cachedEntity.setUploadedOffset(peer.getUploaded());
        cachedEntity.setClientName(peer.getClientName());
        cachedEntity.setPeerId(peer.getPeerId());
        cachedEntity.setLastFlags(peer.getFlags() == null ? "" : peer.getFlags().getLtStdString());
        cachedEntity.setDownloadSpeedMax(Math.max(peer.getDownloadSpeed(), cachedEntity.getDownloadSpeedMax()));
        cachedEntity.setUploadSpeedMax(Math.max(peer.getUploadSpeed(), cachedEntity.getUploadSpeedMax()));
        cachedEntity.setExtensions(peer.getExtensions());
        OffsetDateTime now = OffsetDateTime.now().truncatedTo(ChronoUnit.MILLIS);
        long retentionMs = Main.getProfileConfig() != null
                ? Main.getProfileConfig().getLong("module.peer-analyse-service.swarm-tracking.data-retention-time", 259200000L)
                : 259200000L;
        long refreshMs = retentionMs > 0
                ? Math.min(LAST_TIME_SEEN_REFRESH_INTERVAL.toMillis(), Math.max(1000L, retentionMs / 2))
                : LAST_TIME_SEEN_REFRESH_INTERVAL.toMillis();
        if (cachedEntity.isDirty()
                || cachedEntity.getLastTimeSeen() == null
                || cachedEntity.getLastTimeSeen().isBefore(now.minus(refreshMs, ChronoUnit.MILLIS))) {
            cachedEntity.setLastTimeSeen(now);
        }
    }

    @Override
    public void flushAll() {
        cache.flushAll();
    }

    @Override
    public void closeCache() throws Exception {
        cache.close();
    }

    private void batchFlushDatabase(Stream<Pair<CacheKey, TrackedSwarmEntity>> stream) {
        var list = stream.map(Pair::getRight)
                .filter(TrackedSwarmEntity::isDirty)
                .toList();
        if (list.isEmpty()) return;
        list.forEach(entity -> entity.setDirty(false));
        try {
            transactionTemplate.execute(_ -> {
                list.forEach(baseMapper::upsert);
                return null;
            });
        } catch (Throwable t) {
            list.forEach(entity -> entity.setDirty(true));
            throw t;
        }
    }

    @Override
    public void resetTable() {
        cache.withFlushLock(() -> {
            baseMapper.resetTable();
            cache.invalidateAll();
            purgedCount.set(0);
        });
    }

    @Override
    public long cleanup(@NotNull OffsetDateTime before) {
        flushAll();
        return splitBatchDelete(new LambdaQueryWrapper<TrackedSwarmEntity>()
                .select(TrackedSwarmEntity::getId)
                .lt(TrackedSwarmEntity::getLastTimeSeen, before), purgedCount::addAndGet);
    }

    @Override
    public long getTotalTrackedCount() {
        return count() + purgedCount.get();
    }

    record CacheKey(String ip, int port, String infoHash, String downloader) {
    }
}
