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
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.ExecutionException;

@Service
public class PeerConnectionMetricsTrackServiceImpl extends AbstractCommonService<PeerConnectionMetricsTrackMapper, PeerConnectionMetricsTrackEntity> implements PeerConnectionMetricsTrackService {

    private final PBHCache<@NotNull CacheKey, @NotNull PeerConnectionMetricsTrackEntity> cache = PBHCache
            .<CacheKey, PeerConnectionMetricsTrackEntity>builder()
            .name("peer-connection-metrics")
            .maxSize(ExternalSwitch.parseInt("pbh.module.session-analyse-service-module.cache-size", 4000))
            .expireAfterAccess(Duration.ofMinutes(3))
            .flushInterval(Duration.ofSeconds(30))
            .softCleanValues(true)
            .valueFlusher(this::batchFlushDatabase)
            .build();

    @Autowired
    private TorrentService torrentService;

    public PeerConnectionMetricsTrackServiceImpl(@NotNull TransactionTemplate transactionTemplate) {
        super(transactionTemplate);
    }

    @Override
    public void flushAll() {
        cache.flushAll();
    }

    @Override
    public void withFlushLock(@NotNull Runnable action) {
        cache.withFlushLock(action);
    }

    @Override
    public void closeCache() throws Exception {
        cache.close();
    }

    @Override
    public void reopenCache() {
        cache.reopen();
    }

    private void batchFlushDatabase(List<PeerConnectionMetricsTrackEntity> list) {
        if (list.isEmpty()) return;
        transactionTemplate.execute(_ -> {
            list.forEach(baseMapper::upsert);
            return null;
        });
    }

    @Override
    public int deleteEntries(@NotNull List<PeerConnectionMetricsTrackEntity> entities) {
        if (entities.isEmpty()) return 0;
        int deleted = 0;
        for (int i = 0; i < entities.size(); i += 500) {
            deleted += baseMapper.deleteByIds(entities.subList(i, Math.min(i + 500, entities.size())));
        }
        return deleted;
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
            InetAddress peerInet = peer.getPeerAddress().getAddress().toInetAddress();
            cache.update(cacheKey, key -> {
                PeerConnectionMetricsTrackEntity entity = baseMapper.selectOne(new LambdaQueryWrapper<PeerConnectionMetricsTrackEntity>()
                        .eq(PeerConnectionMetricsTrackEntity::getTimeframeAt, key.timeframeAt())
                        .eq(PeerConnectionMetricsTrackEntity::getDownloader, key.downloader())
                        .eq(PeerConnectionMetricsTrackEntity::getTorrentId, key.torrentId())
                        .eq(PeerConnectionMetricsTrackEntity::getAddress, peerInet)
                        .eq(PeerConnectionMetricsTrackEntity::getPort, key.port())
                );
                if (entity == null) {
                    entity = new PeerConnectionMetricsTrackEntity();
                    entity.setTimeframeAt(key.timeframeAt());
                }
                return entity;
            }, trackEntity -> {
                trackEntity.setPeerId(peer.getPeerId());
                trackEntity.setClientName(peer.getClientName());
                trackEntity.setLastFlags(peer.getFlags() == null ? null : peer.getFlags().getLtStdString());
                trackEntity.setDownloader(downloader.getId());
                trackEntity.setTorrentId(torrentEntity.getId());
                trackEntity.setAddress(peerInet);
                trackEntity.setPort(peer.getPeerAddress().getPort());
            });
        }
    }

    public record CacheKey(OffsetDateTime timeframeAt, String downloader, long torrentId, String address, int port) {
    }
}
