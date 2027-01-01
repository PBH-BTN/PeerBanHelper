package com.ghostchu.peerbanhelper.databasent.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionExtensionsTrackEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import org.jetbrains.annotations.NotNull;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.ExecutionException;

public interface PeerConnectionExtensionsTrackService extends IService<PeerConnectionExtensionsTrackEntity> {
    void flushAll();

    void withFlushLock(@NotNull Runnable action);

    void discardCacheExcept(@NotNull OffsetDateTime timeframeAt);

    int deleteEntries(@NotNull List<PeerConnectionExtensionsTrackEntity> entities);

    void syncPeers(@NotNull Downloader downloader, @NotNull Torrent torrent, @NotNull List<? extends Peer> peers) throws ExecutionException;
}
