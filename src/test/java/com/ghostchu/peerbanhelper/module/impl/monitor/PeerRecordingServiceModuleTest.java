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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PeerRecordingServiceModuleTest {
    private PeerRecordingServiceModule recordingTo(List<PeerRecordCachingEntire> writes) throws Exception {
        return recordingTo(writes, () -> {});
    }

    private PeerRecordingServiceModule recordingTo(List<PeerRecordCachingEntire> writes, Runnable beforeFirstWrite) throws Exception {
        var module = new PeerRecordingServiceModule();
        var dao = mock(PeerRecordService.class);
        var tx = mock(TransactionTemplate.class);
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
            if (writes.isEmpty()) beforeFirstWrite.run();
            entry.setDirty(false);
            writes.add(entry);
            return null;
        }).when(dao).flushToDatabase(any());
        return module;
    }

    @Test
    void coldCachePreservesFirstSampleAgainstPersistedOffsets() throws Exception {
        var writes = new ArrayList<PeerRecordCachingEntire>();
        var module = recordingTo(writes);
        var downloader = mock(Downloader.class);
        var torrent = mock(Torrent.class);
        var task = mock(PipelineTask.class);
        var peer = mock(Peer.class);
        when(peer.getPeerAddress()).thenReturn(new PeerAddress("192.0.2.1", 6881, "192.0.2.1"));
        when(peer.getUploaded()).thenReturn(0L, 300L, 600L);
        when(peer.getDownloaded()).thenReturn(10L, 200L, 400L);
        try {
            for (int i = 0; i < 3; i++) module.onPeersRetrieved(downloader, torrent, List.of(peer), task);
            module.flush();
            assertEquals(2, writes.size());
            assertEquals(1100L, applyOffsets(500L, writes.stream().map(e -> e.getPeer().getUploaded()).toList()));
            assertEquals(900L, applyOffsets(500L, writes.stream().map(e -> e.getPeer().getDownloaded()).toList()));
        } finally {
            module.onDisable();
        }
    }

    @Test
    void flushCannotWriteNewSampleAheadOfResetBaseline() throws Exception {
        var writes = new ArrayList<PeerRecordCachingEntire>();
        var flushing = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var module = recordingTo(writes, () -> {
            flushing.countDown();
            try {
                assertTrue(resume.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        var downloader = mock(Downloader.class);
        var torrent = mock(Torrent.class);
        var task = mock(PipelineTask.class);
        var peer = mock(Peer.class);
        when(peer.getPeerAddress()).thenReturn(new PeerAddress("192.0.2.1", 6881, "192.0.2.1"));
        when(peer.getUploaded()).thenReturn(500L, 0L, 600L);
        Runnable sample = () -> module.onPeersRetrieved(downloader, torrent, List.of(peer), task);
        try (var executor = Executors.newFixedThreadPool(2)) {
            sample.run();
            sample.run();
            // Pause while 500 is being written from the queue and 0 is still in the cache.
            var flush = executor.submit(module::flush);
            assertTrue(flushing.await(5, TimeUnit.SECONDS));
            var update = executor.submit(sample);
            try {
                update.get(300, TimeUnit.MILLISECONDS);
            } catch (TimeoutException expected) {
                // A boundary update waits for the in-flight flush.
            } finally {
                resume.countDown();
            }
            flush.get(5, TimeUnit.SECONDS);
            update.get(5, TimeUnit.SECONDS);
            module.flush();
            assertEquals(List.of(500L, 0L, 600L), writes.stream().map(e -> e.getPeer().getUploaded()).toList());
        } finally {
            module.onDisable();
        }
    }

    private long applyOffsets(long persisted, List<Long> samples) {
        long total = persisted;
        long offset = persisted;
        for (long sample : samples) {
            total += sample < offset ? sample : sample - offset;
            offset = sample;
        }
        return total;
    }

    @Test
    void preservesResetBoundariesAndRefreshesAnUnchangedPeer() throws Exception {
        var writes = new ArrayList<PeerRecordCachingEntire>();
        var module = recordingTo(writes);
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
