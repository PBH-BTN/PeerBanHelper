package com.ghostchu.peerbanhelper.module.impl.monitor;

import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.service.PCBAddressService;
import com.ghostchu.peerbanhelper.databasent.service.PCBRangeService;
import com.ghostchu.peerbanhelper.databasent.service.PeerRecordService;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerRecordServiceImpl.PeerRecordCachingEntire;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.downloader.DownloaderFeatureFlag;
import com.ghostchu.peerbanhelper.event.banwave.PeerUnbanEvent;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.module.impl.rule.ProgressCheatBlocker;
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
import com.ghostchu.peerbanhelper.wrapper.BanMetadata;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import com.ghostchu.peerbanhelper.wrapper.PeerWrapper;
import com.ghostchu.peerbanhelper.wrapper.TorrentWrapper;
import inet.ipaddr.IPAddressString;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PeerCacheIntegrationTest {
    private static PeerAddress address(String ip, int port) {
        return new PeerAddress(ip, port, null, 0, null, 0, ip,
                new IPAddressString(ip).getAddress(), port, false, false);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    void counterResetFlushesOldPeakEvenWhenPortChanges() throws Exception {
        var module = new PeerRecordingServiceModule();
        var dao = mock(PeerRecordService.class);
        set(module, "peerRecordDao", dao);
        set(module, "transactionTemplate", new TransactionTemplate(mock(PlatformTransactionManager.class)));
        var torrent = new TorrentWrapper();
        torrent.setHash("hash");
        for (long bytes : List.of(100L, 150L, 20L, 20L)) {
            var peer = new PeerWrapper();
            var address = address("192.0.2.1", bytes == 20 ? 7890 : 4567);
            peer.setAddress(address);
            peer.setUploaded(bytes);
            module.record("dl", torrent, peer);
            address.applyNat("192.0.2.9", 3333);
        }
        module.flush();
        module.flush();
        var saved = ArgumentCaptor.forClass(PeerRecordCachingEntire.class);
        verify(dao, times(2)).flushToDatabase(saved.capture());
        var peers = saved.getAllValues().stream().map(PeerRecordCachingEntire::getPeer).toList();
        assertEquals(List.of(150L, 20L), peers.stream().map(PeerWrapper::getUploaded).toList());
        assertEquals(List.of(4567, 7890), peers.stream().map(p -> p.getAddress().getPort()).toList());
    }

    @Test
    void failedResetRetainsPeakAndRecordsNextPeer() throws Exception {
        var module = new PeerRecordingServiceModule();
        var dao = mock(PeerRecordService.class);
        set(module, "peerRecordDao", dao);
        set(module, "transactionTemplate", new TransactionTemplate(mock(PlatformTransactionManager.class)));
        var torrent = mock(Torrent.class);
        var dl = mock(Downloader.class);
        var task = mock(PipelineTask.class);
        var first = mock(Peer.class);
        var second = mock(Peer.class);
        when(first.getPeerAddress()).thenReturn(address("192.0.2.1", 123));
        when(second.getPeerAddress()).thenReturn(address("192.0.2.2", 456));
        when(first.getUploaded()).thenReturn(150L, 20L);
        when(second.getUploaded()).thenReturn(50L);
        doThrow(new IllegalStateException("rollback")).doNothing().when(dao).flushToDatabase(any());
        module.onPeersRetrieved(dl, torrent, List.of(first), task);
        module.onPeersRetrieved(dl, torrent, List.of(first, second), task);
        module.flush();
        verify(dao, times(2)).flushToDatabase(argThat(v -> v.getPeer().getUploaded() == 150));
        verify(dao).flushToDatabase(argThat(v -> v.getPeer().getUploaded() == 50));
    }

    @Test
    void rangeAccumulatesBothPeersAndUnbanDiscardsOnlyTheMatchingAddress() throws Exception {
        var rule = new ProgressCheatBlocker();
        var ranges = mock(PCBRangeService.class);
        var addresses = mock(PCBAddressService.class);
        set(rule, "pcbRangeDao", ranges);
        set(rule, "pcbAddressDao", addresses);
        set(rule, "transactionTemplate", new TransactionTemplate(mock(PlatformTransactionManager.class)));
        set(rule, "ipv4PrefixLength", 24);
        set(rule, "maximumDifference", 1.0);
        set(rule, "rewindMaximumDifference", 0.1);
        set(rule, "maxWaitDuration", 60_000L);
        var torrent = mock(Torrent.class);
        when(torrent.getId()).thenReturn("torrent");
        when(torrent.getSize()).thenReturn(1000L);
        var downloader = mock(Downloader.class);
        when(downloader.getId()).thenReturn("dl");
        var task = mock(PipelineTask.class);
        var peer = mock(Peer.class);
        var a = address("192.0.2.1", 123);
        var b = address("192.0.2.2", 456);
        when(peer.getPeerAddress()).thenReturn(a);
        when(peer.getUploaded()).thenReturn(500L);
        when(peer.getProgress()).thenReturn(0.6);
        set(rule, "fastPcbTestPercentage", 0.4);
        when(downloader.getFeatureFlags()).thenReturn(List.of(DownloaderFeatureFlag.UNBAN_IP));
        assertEquals(PeerAction.BAN_FOR_DISCONNECT, rule.shouldBanPeer(torrent, peer, downloader, task).action());
        var disconnect = new BanMetadata();
        disconnect.setBanForDisconnect(true);
        rule.onPeerUnBan(new PeerUnbanEvent(Map.of(a.getAddress(), disconnect)));
        assertEquals(PeerAction.NO_ACTION, rule.shouldBanPeer(torrent, peer, downloader, task).action());
        when(peer.getProgress()).thenReturn(0.0);
        assertEquals(PeerAction.NO_ACTION, rule.shouldBanPeer(torrent, peer, downloader, task).action());
        when(peer.getProgress()).thenReturn(0.2);
        assertEquals(PeerAction.BAN, rule.shouldBanPeer(torrent, peer, downloader, task).action());
        when(peer.getPeerAddress()).thenReturn(b);
        when(peer.getUploaded()).thenReturn(100L);
        rule.shouldBanPeer(torrent, peer, downloader, task);

        var meta = new BanMetadata();
        var wrapper = new TorrentWrapper();
        wrapper.setId("torrent");
        meta.setTorrent(wrapper);
        rule.onPeerUnBan(new PeerUnbanEvent(Map.of(a.getAddress(), meta)));
        for (var name : List.of("prefixCache", "addrCache")) {
            var cache = ProgressCheatBlocker.class.getDeclaredField(name);
            cache.setAccessible(true);
            ((PBHCache<?, ?>) cache.get(rule)).flushAll();
        }
        verify(addresses).deleteEntry("torrent", a.getAddress().toInetAddress());
        verify(addresses, times(1)).upsert(any());
        verify(addresses).upsert(argThat(v -> v.getIp().equals(b.getAddress().toInetAddress())));
        verify(ranges).upsert(argThat(v -> v.getTrackingUploadedIncreaseTotal() == 600
                && v.getRewindCounter() == 1));
    }
}
