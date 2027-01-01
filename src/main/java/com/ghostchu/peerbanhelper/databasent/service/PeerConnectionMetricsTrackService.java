package com.ghostchu.peerbanhelper.databasent.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionMetricsTrackEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.concurrent.ExecutionException;

public interface PeerConnectionMetricsTrackService extends IService<PeerConnectionMetricsTrackEntity> {

    void flushAll();

    void withFlushLock(@NotNull Runnable action);

    void closeCache() throws Exception;

    default void reopenCache() {
    }

    int deleteEntries(@NotNull List<PeerConnectionMetricsTrackEntity> entities);

    void syncPeers(@NotNull Downloader downloader, @NotNull Torrent torrent, @NotNull List<? extends Peer> peers) throws ExecutionException;

}
