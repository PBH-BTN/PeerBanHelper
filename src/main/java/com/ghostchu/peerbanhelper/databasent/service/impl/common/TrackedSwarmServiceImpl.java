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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.ExecutionException;

@Component
@Slf4j
public class TrackedSwarmServiceImpl extends AbstractCommonService<TrackedSwarmMapper, TrackedSwarmEntity> implements TrackedSwarmService {
    @Autowired
    private TransactionTemplate transactionTemplate;
    private final PBHCache<@NotNull CacheKey, @NotNull TrackedSwarmEntity> cache = PBHCache
            .<CacheKey, TrackedSwarmEntity>builder()
            .name("tracked-swarm")
            .maxSize(ExternalSwitch.parseInt("pbh.module.swarm-tracking-module.cache-size", 1000))
            .expireAfterAccess(Duration.ofMinutes(3))
            .flushInterval(Duration.ofSeconds(30))
            .softCleanValues(true)
            .valueFlusher(this::batchFlushDatabase)
            .build();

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
        InetAddress peerInet = peer.getPeerAddress().getAddress().toInetAddress();
        cache.update(cacheKey, key -> {
            TrackedSwarmEntity lastData = baseMapper.selectOne(new LambdaQueryWrapper<TrackedSwarmEntity>()
                    .eq(TrackedSwarmEntity::getIp, peerInet)
                    .eq(TrackedSwarmEntity::getPort, key.port)
                    .eq(TrackedSwarmEntity::getInfoHash, key.infoHash)
                    .eq(TrackedSwarmEntity::getDownloader, key.downloader)
                    .orderByDesc(TrackedSwarmEntity::getId)
                    .last("LIMIT 1")
            );

            if (lastData != null) {
                lastData.setLastTimeSeen(OffsetDateTime.now());
                return lastData;
            }

            var entity = new TrackedSwarmEntity(
                    null,
                    peerInet,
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
                    peer.getUploadSpeed()
            );
            entity.setDirty(true);
            return entity;
        }, cachedEntity -> {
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
            cachedEntity.setLastTimeSeen(OffsetDateTime.now());
            cachedEntity.setDownloadSpeedMax(Math.max(peer.getDownloadSpeed(), cachedEntity.getDownloadSpeedMax()));
            cachedEntity.setUploadSpeedMax(Math.max(peer.getUploadSpeed(), cachedEntity.getUploadSpeedMax()));
        });
    }

    @Override
    public void flushAll() {
        cache.flush();
    }

    @Override
    public void closeCache() throws Exception {
        cache.close();
    }

    private void batchFlushDatabase(List<TrackedSwarmEntity> entities) {
        transactionTemplate.execute(_ -> {
            entities.forEach(baseMapper::upsert);
            return null;
        });
    }

    @Override
    public void resetTable() {
        cache.invalidateAll();
        baseMapper.resetTable();
    }

    record CacheKey(String ip, int port, String infoHash, String downloader) {
    }
}
