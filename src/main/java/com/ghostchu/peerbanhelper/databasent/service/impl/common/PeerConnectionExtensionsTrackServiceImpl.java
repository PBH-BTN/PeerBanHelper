package com.ghostchu.peerbanhelper.databasent.service.impl.common;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.ghostchu.peerbanhelper.ExternalSwitch;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerConnectionExtensionsTrackMapper;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionExtensionsTrackService;
import com.ghostchu.peerbanhelper.databasent.service.TorrentService;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionExtensionsTrackEntity;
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
public class PeerConnectionExtensionsTrackServiceImpl extends AbstractCommonService<PeerConnectionExtensionsTrackMapper, PeerConnectionExtensionsTrackEntity> implements PeerConnectionExtensionsTrackService {
    private static final int DELETE_BATCH_SIZE = 500;
    private static final Comparator<PeerConnectionExtensionsTrackEntity> NATURAL_KEY_COMPARATOR = Comparator
            .<PeerConnectionExtensionsTrackEntity, Instant>comparing(e -> e.getTimeframeAt() == null ? null : e.getTimeframeAt().toInstant(), Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(PeerConnectionExtensionsTrackEntity::getDownloader, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(PeerConnectionExtensionsTrackEntity::getTorrentId, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(e -> e.getAddress() == null ? null : e.getAddress().getHostAddress(), Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparingInt(PeerConnectionExtensionsTrackEntity::getPort)
            .thenComparing(PeerConnectionExtensionsTrackEntity::getExtension, Comparator.nullsFirst(Comparator.naturalOrder()));

    private final Object storeLock = new Object();
    private volatile WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionExtensionsTrackEntity> store = createStore();

    private WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionExtensionsTrackEntity> createStore() {
        return WriteBehindStore.<@NotNull CacheKey, @NotNull PeerConnectionExtensionsTrackEntity>builder("ExtensionsTrack")
                .maxCapacity(ExternalSwitch.parseInt("pbh.module.extension-analyse-service-module.cache-size", 2000))
                .expireAfterAccessMillis(3 * 60 * 1000L)
                .softValues(true)
                .snapshotter(PeerConnectionExtensionsTrackServiceImpl::snapshot)
                .comparator(NATURAL_KEY_COMPARATOR)
                .batchWriter(this::batchFlushDatabase)
                .build();
    }

    private WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionExtensionsTrackEntity> getStore() {
        WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionExtensionsTrackEntity> current = this.store;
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

    public PeerConnectionExtensionsTrackServiceImpl(@NotNull TransactionTemplate transactionTemplate) {
        super(transactionTemplate);
    }

    @Override
    public void flushAll() {
        WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionExtensionsTrackEntity> current = this.store;
        if (current != null && !current.isClosed()) {
            current.flushAll();
        }
    }

    @Override
    public void flushAndRun(@NotNull Runnable action) {
        WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionExtensionsTrackEntity> current = this.store;
        if (current != null && !current.isClosed()) {
            current.flushAndRun(true, action);
        } else {
            action.run();
        }
    }

    @Override
    public void closeCache() {
        synchronized (storeLock) {
            WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionExtensionsTrackEntity> current = this.store;
            if (current != null) {
                current.close();
            }
        }
    }

    private static PeerConnectionExtensionsTrackEntity snapshot(PeerConnectionExtensionsTrackEntity entity) {
        return new PeerConnectionExtensionsTrackEntity(
                entity.getId(),
                entity.getTimeframeAt(),
                entity.getDownloader(),
                entity.getTorrentId(),
                entity.getAddress(),
                entity.getPort(),
                entity.getPeerId(),
                entity.getClientName(),
                entity.getExtension()
        );
    }

    private void batchFlushDatabase(List<PeerConnectionExtensionsTrackEntity> snapshots) {
        if (snapshots.isEmpty()) {
            return;
        }
        transactionTemplate.executeWithoutResult(_ -> snapshots.forEach(baseMapper::upsert));
    }

    @Override
    public int deleteEntries(@NotNull List<PeerConnectionExtensionsTrackEntity> entities) {
        if (entities.isEmpty()) {
            return 0;
        }
        int[] total = {0};
        WriteBehindStore<@NotNull CacheKey, @NotNull PeerConnectionExtensionsTrackEntity> current = this.store;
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
        boolean hasAnyExtension = peers.stream()
                .anyMatch(p -> !p.isHandshaking() && p.getExtensions() != null && !p.getExtensions().isEmpty());
        if (!hasAnyExtension) {
            return;
        }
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
            List<String> extensions = peer.getExtensions();
            if (extensions == null || extensions.isEmpty()) continue;
            String compressedAddress = peer.getPeerAddress().getAddress().toCompressedString();
            int port = peer.getPeerAddress().getPort();
            for (String extension : extensions) {
                if (extension == null || extension.isBlank()) continue;
                CacheKey cacheKey = new CacheKey(
                        timeframeAt,
                        downloader.getId(),
                        torrentEntity.getId(),
                        compressedAddress,
                        port,
                        extension
                );
                getStore().update(cacheKey, () -> {
                    PeerConnectionExtensionsTrackEntity entity = baseMapper.selectOne(new LambdaQueryWrapper<PeerConnectionExtensionsTrackEntity>()
                            .eq(PeerConnectionExtensionsTrackEntity::getTimeframeAt, cacheKey.timeframeAt())
                            .eq(PeerConnectionExtensionsTrackEntity::getDownloader, cacheKey.downloader())
                            .eq(PeerConnectionExtensionsTrackEntity::getTorrentId, cacheKey.torrentId())
                            .eq(PeerConnectionExtensionsTrackEntity::getAddress, InetAddress.getByName(cacheKey.address()))
                            .eq(PeerConnectionExtensionsTrackEntity::getPort, cacheKey.port())
                            .eq(PeerConnectionExtensionsTrackEntity::getExtension, cacheKey.extension())
                    );
                    if (entity == null) {
                        entity = new PeerConnectionExtensionsTrackEntity();
                        entity.setTimeframeAt(cacheKey.timeframeAt());
                        entity.setDownloader(cacheKey.downloader());
                        entity.setTorrentId(cacheKey.torrentId());
                        entity.setAddress(InetAddress.getByName(cacheKey.address()));
                        entity.setPort(cacheKey.port());
                        entity.setExtension(cacheKey.extension());
                    }
                    return entity;
                }, trackEntity -> {
                    trackEntity.setPeerId(stripNul(peer.getPeerId()));
                    trackEntity.setClientName(stripNul(peer.getClientName()));
                    trackEntity.setExtension(extension);
                    trackEntity.setDownloader(downloader.getId());
                    trackEntity.setTorrentId(torrentEntity.getId());
                    trackEntity.setAddress(peer.getPeerAddress().getAddress().toInetAddress());
                    trackEntity.setPort(port);
                });
            }
        }
    }

    public record CacheKey(OffsetDateTime timeframeAt, String downloader, long torrentId, String address, int port, String extension) {
    }
}
