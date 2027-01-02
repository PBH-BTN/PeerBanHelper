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
import com.ghostchu.peerbanhelper.util.Pair;
import com.ghostchu.peerbanhelper.util.TimeUtil;
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

@Service
public class PeerConnectionExtensionsTrackServiceImpl extends AbstractCommonService<PeerConnectionExtensionsTrackMapper, PeerConnectionExtensionsTrackEntity> implements PeerConnectionExtensionsTrackService {
    private static final int MAX_EXTENSION_LENGTH = 128;

    private final PBHCache<@NotNull CacheKey, @NotNull PeerConnectionExtensionsTrackEntity> cache = new PBHCache<>(
            ExternalSwitch.parseInt("pbh.module.extension-analyse-service-module.cache-size", 8000),
            null,
            3 * 60 * 1000L,
            false,
            false,
            true,
            this::batchFlushDatabase
    );

    @Autowired
    private TorrentService torrentService;

    public PeerConnectionExtensionsTrackServiceImpl(@NotNull TransactionTemplate transactionTemplate) {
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
    public void discardCacheExcept(@NotNull OffsetDateTime timeframeAt) {
        cache.discardIf(key -> !timeframeAt.equals(key.timeframeAt()));
    }


    private void batchFlushDatabase(Stream<Pair<CacheKey, PeerConnectionExtensionsTrackEntity>> stream) {
        var list = stream.map(Pair::getRight).toList();
        if (list.isEmpty()) return;
        transactionTemplate.execute(_ -> {
            list.forEach(baseMapper::upsert);
            return null;
        });
    }

    @Override
    public int deleteEntries(@NotNull List<PeerConnectionExtensionsTrackEntity> entities) {
        if (entities.isEmpty()) return 0;
        int deleted = 0;
        for (int i = 0; i < entities.size(); i += 500) {
            deleted += baseMapper.deleteByIds(entities.subList(i, Math.min(i + 500, entities.size())));
        }
        return deleted;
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
        AtomicReference<ExecutionException> failure = new AtomicReference<>();
        cache.withFlushLock(() -> {
            OffsetDateTime timeframeAt = TimeUtil.getStartOfToday(System.currentTimeMillis());
            try {
                for (Peer peer : peers) {
                    if (peer.isHandshaking()) continue;
                    List<String> extensions = peer.getExtensions();
                    if (extensions == null || extensions.isEmpty()) continue;
                    String compressedAddress = peer.getPeerAddress().getAddress().toCompressedString();
                    int port = peer.getPeerAddress().getPort();
                    for (String extension : extensions) {
                        if (extension == null || extension.isBlank()) continue;
                        String normalizedExtension = extension.length() > MAX_EXTENSION_LENGTH
                                ? extension.substring(0, MAX_EXTENSION_LENGTH)
                                : extension;
                        CacheKey cacheKey = new CacheKey(
                                timeframeAt,
                                downloader.getId(),
                                torrentEntity.getId(),
                                compressedAddress,
                                port,
                                normalizedExtension
                        );
                        PeerConnectionExtensionsTrackEntity trackEntity = cache.get(cacheKey, () -> {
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
                            }
                            return entity;
                        });
                        trackEntity.setPeerId(peer.getPeerId());
                        trackEntity.setClientName(peer.getClientName());
                        trackEntity.setExtension(normalizedExtension);
                        trackEntity.setDownloader(downloader.getId());
                        trackEntity.setTorrentId(torrentEntity.getId());
                        trackEntity.setAddress(peer.getPeerAddress().getAddress().toInetAddress());
                        trackEntity.setPort(port);
                    }
                }
            } catch (ExecutionException e) {
                failure.set(e);
            }
        });
        if (failure.get() != null) {
            throw failure.get();
        }
    }

    public record CacheKey(OffsetDateTime timeframeAt, String downloader, long torrentId, String address, int port, String extension) {
    }
}
