package com.ghostchu.peerbanhelper.databasent.service.impl.common;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerConnectionMetricsTrackMapper;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionMetricsTrackService;
import com.ghostchu.peerbanhelper.databasent.service.TorrentService;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionMetricsTrackEntity;
import com.ghostchu.peerbanhelper.databasent.table.TorrentEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.util.TimeUtil;
import com.ghostchu.peerbanhelper.util.iocache.WriteBehindStore;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutionException;

@Service
public class PeerConnectionMetricsTrackServiceImpl extends AbstractCommonService<PeerConnectionMetricsTrackMapper, PeerConnectionMetricsTrackEntity> implements PeerConnectionMetricsTrackService {
    private static final int DELETE_BATCH_SIZE = 500;
    private static final Comparator<PeerConnectionMetricsTrackEntity> NATURAL_KEY_COMPARATOR = Comparator
            .<PeerConnectionMetricsTrackEntity, Instant>comparing(e -> e.getTimeframeAt() == null ? null : e.getTimeframeAt().toInstant(), Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(PeerConnectionMetricsTrackEntity::getDownloader, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(PeerConnectionMetricsTrackEntity::getTorrentId, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(e -> e.getAddress() == null ? null : e.getAddress().getHostAddress(), Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparingInt(PeerConnectionMetricsTrackEntity::getPort);

    private final Object storeLock = new Object();
    private volatile WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionMetricsTrackEntity> store = createStore();

    private WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionMetricsTrackEntity> createStore() {
        return WriteBehindStore.<@NotNull CacheKey, @NotNull PeerConnectionMetricsTrackEntity>builder("MetricsTrack")
                .maxCapacity(ExternalSwitch.parseInt("pbh.module.session-analyse-service-module.cache-size", 1000))
                .expireAfterAccessMillis(3 * 60 * 1000L)
                .softValues(true)
                .snapshotter(PeerConnectionMetricsTrackServiceImpl::snapshot)
                .comparator(NATURAL_KEY_COMPARATOR)
                .batchWriter(this::batchFlushDatabase)
                .build();
    }

    private WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionMetricsTrackEntity> getStore() {
        WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionMetricsTrackEntity> current = this.store;
        if (current == null || current.isClosed()) {
            synchronized (storeLock) {
                current = this.store;
                if (current == null || current.isClosed()) {
                    current = createStore();
                    this.store = current;
                }
            }
        }
        return current;
    }

    @Autowired
    private TorrentService torrentService;

    public PeerConnectionMetricsTrackServiceImpl(@NotNull TransactionTemplate transactionTemplate) {
        super(transactionTemplate);
    }

    @Override
    public void flushAll() {
        WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionMetricsTrackEntity> current = this.store;
        if (current != null && !current.isClosed()) {
            current.flushAll();
        }
    }

    @Override
    public void flushAndRun(@NotNull Runnable action) {
        WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionMetricsTrackEntity> current = this.store;
        if (current != null && !current.isClosed()) {
            current.flushAndRun(true, action);
        } else {
            action.run();
        }
    }

    @Override
    public void closeCache() {
        synchronized (storeLock) {
            WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionMetricsTrackEntity> current = this.store;
            if (current != null) {
                current.close();
            }
        }
    }

    private static PeerConnectionMetricsTrackEntity snapshot(PeerConnectionMetricsTrackEntity entity) {
        return new PeerConnectionMetricsTrackEntity(
                entity.getId(),
                entity.getTimeframeAt(),
                entity.getDownloader(),
                entity.getTorrentId(),
                entity.getAddress(),
                entity.getPort(),
                entity.getPeerId(),
                entity.getClientName(),
                entity.getLastFlags()
        );
    }

    private void batchFlushDatabase(List<PeerConnectionMetricsTrackEntity> snapshots) {
        if (snapshots.isEmpty()) {
            return;
        }
        transactionTemplate.executeWithoutResult(_ -> snapshots.forEach(baseMapper::upsert));
    }

    @Override
    public int deleteEntries(@NotNull List<PeerConnectionMetricsTrackEntity> entities) {
        if (entities.isEmpty()) {
            return 0;
        }
        int[] total = {0};
        WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionMetricsTrackEntity> current = this.store;
        if (current != null && !current.isClosed()) {
            current.runSerialized(() -> {
                for (int i = 0; i < entities.size(); i += DELETE_BATCH_SIZE) {
                    var batch = entities.subList(i, Math.min(i + DELETE_BATCH_SIZE, entities.size()));
                    total[0] += baseMapper.deleteByIds(batch);
                }
            });
        } else {
            for (int i = 0; i < entities.size(); i += DELETE_BATCH_SIZE) {
                var batch = entities.subList(i, Math.min(i + DELETE_BATCH_SIZE, entities.size()));
                total[0] += baseMapper.deleteByIds(batch);
            }
        }
        return total[0];
    }

    @Override
    public void syncPeers(@NotNull Downloader downloader, @NotNull Torrent torrent, @NotNull List<? extends Peer> peers) throws ExecutionException {
        TorrentEntity torrentEntity = torrentService.createIfNotExists(new TorrentEntity(
                null,
                torrent.getHash(),
                torrent.getName(),
                torrent.getSize(),
                torrent.isPrivate()
        ));
        OffsetDateTime timeframeAt = TimeUtil.getStartOfToday(System.currentTimeMillis());
        for (Peer peer : peers) {
            if (peer.isHandshaking()) continue;
            CacheKey cacheKey = new CacheKey(
                    timeframeAt,
                    downloader.getId(),
                    torrentEntity.getId(),
                    peer.getPeerAddress().getAddress().toCompressedString(),
                    peer.getPeerAddress().getPort()
            );
            getStore().update(cacheKey, () -> {
                PeerConnectionMetricsTrackEntity entity = baseMapper.selectOne(new LambdaQueryWrapper<PeerConnectionMetricsTrackEntity>()
                        .eq(PeerConnectionMetricsTrackEntity::getTimeframeAt, cacheKey.timeframeAt())
                        .eq(PeerConnectionMetricsTrackEntity::getDownloader, cacheKey.downloader())
                        .eq(PeerConnectionMetricsTrackEntity::getTorrentId, cacheKey.torrentId())
                        .eq(PeerConnectionMetricsTrackEntity::getAddress, InetAddress.getByName(cacheKey.address()))
                        .eq(PeerConnectionMetricsTrackEntity::getPort, cacheKey.port())
                );
                if (entity == null) {
                    entity = new PeerConnectionMetricsTrackEntity();
                    entity.setTimeframeAt(cacheKey.timeframeAt());
                    entity.setDownloader(cacheKey.downloader());
                    entity.setTorrentId(cacheKey.torrentId());
                    entity.setAddress(InetAddress.getByName(cacheKey.address()));
                    entity.setPort(cacheKey.port());
                }
                return entity;
            }, trackEntity -> {
                trackEntity.setPeerId(stripNul(peer.getPeerId()));
                trackEntity.setClientName(stripNul(peer.getClientName()));
                trackEntity.setLastFlags(peer.getFlags() == null ? null : peer.getFlags().getLtStdString());
                trackEntity.setDownloader(downloader.getId());
                trackEntity.setTorrentId(torrentEntity.getId());
                trackEntity.setAddress(peer.getPeerAddress().getAddress().toInetAddress());
                trackEntity.setPort(peer.getPeerAddress().getPort());
            });
        }
    }

    public record CacheKey(OffsetDateTime timeframeAt, String downloader, long torrentId, String address, int port) {
    }
}
