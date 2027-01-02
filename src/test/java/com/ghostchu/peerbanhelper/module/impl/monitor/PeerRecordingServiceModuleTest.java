package com.ghostchu.peerbanhelper.module.impl.monitor;

import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.service.PeerRecordService;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerRecordServiceImpl.PeerRecordCachingEntire;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PeerRecordingServiceModuleTest {
    @Test
    void preservesResetBoundariesAndRefreshesAnUnchangedPeer() throws Exception {
        var module = new PeerRecordingServiceModule();
        var dao = mock(PeerRecordService.class);
        var tx = mock(TransactionTemplate.class);
        var writes = new ArrayList<PeerRecordCachingEntire>();
        var daoField = module.getClass().getDeclaredField("peerRecordDao");
        daoField.setAccessible(true);
        daoField.set(module, dao);
        var txField = module.getClass().getDeclaredField("transactionTemplate");
        txField.setAccessible(true);
        txField.set(module, tx);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        doAnswer(inv -> {
            PeerRecordCachingEntire entry = inv.getArgument(0);
            entry.setDirty(false);
            writes.add(entry);
            return null;
        }).when(dao).flushToDatabase(any());
        var downloader = mock(Downloader.class);
        var torrent = mock(Torrent.class);
        var task = mock(PipelineTask.class);
        var peer = mock(Peer.class);
        when(peer.getPeerAddress()).thenReturn(new PeerAddress("192.0.2.1", 6881, "192.0.2.1"));
        when(peer.getUploaded()).thenReturn(500L, 0L, 600L, 650L);
        when(peer.getDownloaded()).thenReturn(100L, 200L, 0L, 300L);
        try {
            for (int i = 0; i < 4; i++) module.onPeersRetrieved(downloader, torrent, List.of(peer), task);
            module.flush();
            assertEquals(List.of(500L, 0L, 600L, 650L), writes.stream().map(e -> e.getPeer().getUploaded()).toList());
            assertEquals(List.of(100L, 200L, 0L, 300L), writes.stream().map(e -> e.getPeer().getDownloaded()).toList());
            var last = writes.getLast();
            last.setTimestamp(last.getTimestamp().minusMinutes(1));
            module.onPeersRetrieved(downloader, torrent, List.of(peer), task);
            module.flush();
            assertEquals(5, writes.size());
            assertTrue(writes.getLast().getTimestamp().isAfter(last.getTimestamp()));
        } finally {
            module.onDisable();
        }
    }
}
