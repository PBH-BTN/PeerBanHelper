package com.ghostchu.peerbanhelper.databasent.service.impl.common;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.mapper.java.TrackedSwarmMapper;
import com.ghostchu.peerbanhelper.databasent.service.TrackedSwarmService;
import com.ghostchu.peerbanhelper.databasent.table.tmp.TrackedSwarmEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
import com.ghostchu.peerbanhelper.util.query.Pageable;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;

@Component
@Slf4j
public class TrackedSwarmServiceImpl extends AbstractCommonService<TrackedSwarmMapper, TrackedSwarmEntity> implements TrackedSwarmService {
    private static final Duration LAST_TIME_SEEN_REFRESH_INTERVAL = Duration.ofHours(1);
    private final AtomicLong purgedCount = new AtomicLong(0);
    private final PBHCache<@NotNull CacheKey, @NotNull TrackedSwarmEntity> cache = new PBHCache<>(
            ExternalSwitch.parseInt("pbh.module.swarm-tracking-module.cache-size", 4000),
            TrackedSwarmEntity::snapshot, this::batchFlushDatabase);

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
        var reported = peer.getExtensions();
        var extensions = reported == null ? null : new ArrayList<>(reported);
        cache.compute(cacheKey, () -> {

            TrackedSwarmEntity lastData = baseMapper.selectOne(new LambdaQueryWrapper<TrackedSwarmEntity>()
                    .eq(TrackedSwarmEntity::getIp, peer.getPeerAddress().getAddress().toInetAddress())
                    .eq(TrackedSwarmEntity::getPort, cacheKey.port)
                    .eq(TrackedSwarmEntity::getInfoHash, cacheKey.infoHash)
                    .eq(TrackedSwarmEntity::getDownloader, cacheKey.downloader)
                    .orderByDesc(TrackedSwarmEntity::getId)
                    .last("LIMIT 1")
            );

            if (lastData != null) {
                lastData.setLastTimeSeen(OffsetDateTime.now());
                return lastData;
            }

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
                    OffsetDateTime.now(),
                    OffsetDateTime.now(),
                    peer.getDownloadSpeed(),
                    peer.getUploadSpeed(),
                    extensions
            );
            entity.setDirty(true);
            return entity;
        }, cachedEntity -> {
            update(cachedEntity, peer, extensions);
            return null;
        });
    }

    private void update(TrackedSwarmEntity cachedEntity, Peer peer, List<String> extensions) {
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
        cachedEntity.setExtensions(extensions);
        OffsetDateTime now = OffsetDateTime.now();
        if (cachedEntity.isDirty()
                || cachedEntity.getLastTimeSeen() == null
                || cachedEntity.getLastTimeSeen().isBefore(now.minus(LAST_TIME_SEEN_REFRESH_INTERVAL))) {
            cachedEntity.setLastTimeSeen(now);
        }
    }

    @Override
    public void flushAll() {
        cache.flushAll();
    }

    @Override
    public void startCache() {
        cache.start();
    }

    @Override
    public void closeCache() throws Exception {
        cache.close();
    }

    private void batchFlushDatabase(List<TrackedSwarmEntity> values) {
        transactionTemplate.executeWithoutResult(_ -> values.forEach(baseMapper::upsert));
    }

    @Override
    public void resetTable() {
        cache.discard(_ -> true, () -> {
            baseMapper.resetTable();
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
