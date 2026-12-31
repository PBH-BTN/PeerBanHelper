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
import com.ghostchu.peerbanhelper.util.Pair;
import com.ghostchu.peerbanhelper.util.TimeUtil;
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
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
import java.util.stream.Stream;

@Service
public class PeerConnectionMetricsTrackServiceImpl extends AbstractCommonService<PeerConnectionMetricsTrackMapper, PeerConnectionMetricsTrackEntity> implements PeerConnectionMetricsTrackService {

    private final PBHCache<@NotNull CacheKey, @NotNull PeerConnectionMetricsTrackEntity> cache = new PBHCache<>(
            ExternalSwitch.parseInt("pbh.module.session-analyse-service-module.cache-size", 1000),
            null,
            3 * 60 * 1000L,
            false,
            false,
            true,
            this::batchFlushDatabase
    );

    @Autowired
    private TorrentService torrentService;

    public PeerConnectionMetricsTrackServiceImpl(@NotNull TransactionTemplate transactionTemplate) {
        super(transactionTemplate);
    }

    private static final int DELETE_BATCH_SIZE = 500;
    private static final Comparator<PeerConnectionMetricsTrackEntity> NATURAL_KEY_COMPARATOR = Comparator
            .<PeerConnectionMetricsTrackEntity, Instant>comparing(e -> e.getTimeframeAt() == null ? null : e.getTimeframeAt().toInstant(), Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(PeerConnectionMetricsTrackEntity::getDownloader, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(PeerConnectionMetricsTrackEntity::getTorrentId, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(e -> e.getAddress() == null ? null : e.getAddress().getHostAddress(), Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparingInt(PeerConnectionMetricsTrackEntity::getPort);

    @Override
    public void flushAll() {
        cache.flushAll();
    }

    @Override
    public void flushAndRun(@NotNull Runnable action) {
        cache.withFlushLock(() -> {
            cache.flushAndInvalidateAll();
            action.run();
        });
    }

    @Override
    public void closeCache() throws Exception {
        cache.close();
    }

    private PeerConnectionMetricsTrackEntity snapshot(PeerConnectionMetricsTrackEntity entity) {
        synchronized (entity) {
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
    }

    private void batchFlushDatabase(Stream<Pair<CacheKey, PeerConnectionMetricsTrackEntity>> stream) {
        List<PeerConnectionMetricsTrackEntity> snapshots = stream
                .map(Pair::getRight)
                .map(this::snapshot)
                .sorted(NATURAL_KEY_COMPARATOR)
                .toList();
        if (snapshots.isEmpty()) {
            return;
        }
        cache.withFlushLock(() -> transactionTemplate.executeWithoutResult(_ -> snapshots.forEach(baseMapper::upsert)));
    }

    @Override
    public int deleteEntries(@NotNull List<PeerConnectionMetricsTrackEntity> entities) {
        if (entities.isEmpty()) {
            return 0;
        }
        int[] total = {0};
        cache.withFlushLock(() -> {
            for (int i = 0; i < entities.size(); i += DELETE_BATCH_SIZE) {
                var batch = entities.subList(i, Math.min(i + DELETE_BATCH_SIZE, entities.size()));
                total[0] += baseMapper.deleteByIds(batch);
            }
        });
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
        for (Peer peer : peers) {
            if (peer.isHandshaking()) continue;
            CacheKey cacheKey = new CacheKey(
                    TimeUtil.getStartOfToday(System.currentTimeMillis()),
                    downloader.getId(),
                    torrentEntity.getId(),
                    peer.getPeerAddress().getAddress().toCompressedString(),
                    peer.getPeerAddress().getPort()
            );
            PeerConnectionMetricsTrackEntity trackEntity = cache.get(cacheKey, () -> {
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
                }
                return entity;
            });
            synchronized (trackEntity) {
                trackEntity.setPeerId(peer.getPeerId());
                trackEntity.setClientName(peer.getClientName());
                trackEntity.setLastFlags(peer.getFlags() == null ? null : peer.getFlags().getLtStdString());
                trackEntity.setDownloader(downloader.getId());
                trackEntity.setTorrentId(torrentEntity.getId());
                trackEntity.setAddress(peer.getPeerAddress().getAddress().toInetAddress());
                trackEntity.setPort(peer.getPeerAddress().getPort());
            }
            //baseMapper.insertOrUpdate(trackEntity);
        }
    }

    public record CacheKey(OffsetDateTime timeframeAt, String downloader, long torrentId, String address, int port) {
    }
}
