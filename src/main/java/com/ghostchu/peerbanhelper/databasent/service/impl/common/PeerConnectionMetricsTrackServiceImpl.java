package com.ghostchu.peerbanhelper.databasent.service.impl.common;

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

import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.ExecutionException;

@Service
public class PeerConnectionMetricsTrackServiceImpl extends AbstractCommonService<PeerConnectionMetricsTrackMapper, PeerConnectionMetricsTrackEntity> implements PeerConnectionMetricsTrackService {

    private final PBHCache<@NotNull CacheKey, @NotNull PeerConnectionMetricsTrackEntity> cache = new PBHCache<>(
            ExternalSwitch.parseInt("pbh.module.session-analyse-service-module.cache-size", 4000),
            value -> value, this::batchFlushDatabase);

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
    public void startCache() {
        cache.start();
    }

    @Override
    public void closeCache() throws Exception {
        cache.close();
    }

    private void batchFlushDatabase(List<PeerConnectionMetricsTrackEntity> values) {
        transactionTemplate.executeWithoutResult(_ -> values.forEach(baseMapper::upsert));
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
            var trackEntity = new PeerConnectionMetricsTrackEntity().setTimeframeAt(cacheKey.timeframeAt());
            trackEntity.setPeerId(peer.getPeerId());
            trackEntity.setClientName(peer.getClientName());
            trackEntity.setLastFlags(peer.getFlags() == null ? null : peer.getFlags().getLtStdString());
            trackEntity.setDownloader(downloader.getId());
            trackEntity.setTorrentId(torrentEntity.getId());
            trackEntity.setAddress(peer.getPeerAddress().getAddress().toInetAddress());
            trackEntity.setPort(peer.getPeerAddress().getPort());
            cache.put(cacheKey, trackEntity);
        }
    }

    public record CacheKey(OffsetDateTime timeframeAt, String downloader, long torrentId, String address, int port) {
    }
}
