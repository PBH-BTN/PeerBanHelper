package com.ghostchu.peerbanhelper.module.impl.rule;

import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.service.PCBAddressService;
import com.ghostchu.peerbanhelper.databasent.service.PCBRangeService;
import com.ghostchu.peerbanhelper.databasent.table.PCBAddressEntity;
import com.ghostchu.peerbanhelper.databasent.table.PCBRangeEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.module.PeerAction;
import com.ghostchu.peerbanhelper.util.TimeUtil;
import com.ghostchu.peerbanhelper.util.iocache.PBHCache;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import inet.ipaddr.IPAddressString;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProgressCheatBlockerTest {
    private ProgressCheatBlocker pcb;
    private PCBAddressService pcbAddressDao;
    private PCBRangeService pcbRangeDao;
    private PBHCache<ProgressCheatBlocker.CacheKeyAddr, PCBAddressEntity> addrCache;
    private PBHCache<ProgressCheatBlocker.CacheKeyPrefix, PCBRangeEntity> prefixCache;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        pcb = new ProgressCheatBlocker();
        pcbAddressDao = mock(PCBAddressService.class);
        pcbRangeDao = mock(PCBRangeService.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });

        setField(pcb, "pcbAddressDao", pcbAddressDao);
        setField(pcb, "pcbRangeDao", pcbRangeDao);
        setField(pcb, "transactionTemplate", tx);
        setField(pcb, "ipv4PrefixLength", 24);
        setField(pcb, "ipv6PrefixLength", 64);
        setField(pcb, "torrentMinimumSize", 1024L);
        setField(pcb, "blockExcessiveClients", true);
        setField(pcb, "excessiveThreshold", 2.0);
        setField(pcb, "maximumDifference", 0.5);
        setField(pcb, "rewindMaximumDifference", 0.5);
        setField(pcb, "fastPcbTestPercentage", 0.0);
        setField(pcb, "blockAbnormalColdStart", false);

        addrCache = (PBHCache<ProgressCheatBlocker.CacheKeyAddr, PCBAddressEntity>) getField(pcb, "addrCache");
        prefixCache = (PBHCache<ProgressCheatBlocker.CacheKeyPrefix, PCBRangeEntity>) getField(pcb, "prefixCache");
    }

    @AfterEach
    void tearDown() throws Exception {
        addrCache.close();
        prefixCache.close();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static Downloader mockDownloader() {
        Downloader downloader = mock(Downloader.class);
        when(downloader.getId()).thenReturn("dl-1");
        return downloader;
    }

    private static Torrent mockTorrent() {
        Torrent torrent = mock(Torrent.class);
        when(torrent.getId()).thenReturn("torrent-1");
        when(torrent.getSize()).thenReturn(10_000L);
        when(torrent.getCompletedSize()).thenReturn(10_000L);
        return torrent;
    }

    private static Peer mockPeer(String ip, int port, long uploaded, long uploadSpeed, double progress) {
        Peer peer = mock(Peer.class);
        when(peer.isHandshaking()).thenReturn(false);
        var address = mock(PeerAddress.class);
        when(address.getAddress()).thenReturn(new IPAddressString(ip).getAddress());
        when(address.getIp()).thenReturn(ip);
        when(address.getPort()).thenReturn(port);
        when(peer.getPeerAddress()).thenReturn(address);
        when(peer.getUploaded()).thenReturn(uploaded);
        when(peer.getUploadSpeed()).thenReturn(uploadSpeed);
        when(peer.getProgress()).thenReturn(progress);
        return peer;
    }

    @Test
    void nonUploadingReconnectResetsCachedUploadBaselineAndCountsNextUpload() {
        Downloader downloader = mockDownloader();
        Torrent torrent = mockTorrent();
        PipelineTask<?> task = mock(PipelineTask.class);

        Peer firstSession = mockPeer("192.0.2.10", 6881, 500L, 100L, 0.5);
        assertEquals(PeerAction.NO_ACTION, pcb.shouldBanPeer(torrent, firstSession, downloader, task).action());

        Peer reconnectedIdle = mockPeer("192.0.2.10", 6881, 0L, 0L, 0.5);
        assertEquals(PeerAction.NO_ACTION, pcb.shouldBanPeer(torrent, reconnectedIdle, downloader, task).action());

        Peer secondSession = mockPeer("192.0.2.10", 6881, 600L, 100L, 0.5);
        assertEquals(PeerAction.NO_ACTION, pcb.shouldBanPeer(torrent, secondSession, downloader, task).action());

        PCBAddressEntity addrEntity = addrCache.asMap().values().iterator().next();
        PCBRangeEntity rangeEntity = prefixCache.asMap().values().iterator().next();
        assertEquals(1100L, addrEntity.getTrackingUploadedIncreaseTotal());
        assertEquals(1100L, rangeEntity.getTrackingUploadedIncreaseTotal());
        assertEquals(600L, addrEntity.getLastReportUploaded());
        assertEquals(600L, rangeEntity.getLastReportUploaded());
    }

    @Test
    void nonUploadingReconnectResetsEvictedDatabaseUploadBaseline() throws Exception {
        Downloader downloader = mockDownloader();
        Torrent torrent = mockTorrent();
        PipelineTask<?> task = mock(PipelineTask.class);
        InetAddress ip = InetAddress.getByName("192.0.2.20");

        PCBAddressEntity storedAddr = new PCBAddressEntity(
                1L, ip, 6881, "torrent-1", 0.5, 500L, 500L, 0, 0,
                OffsetDateTime.now(), OffsetDateTime.now(), "dl-1",
                TimeUtil.zeroOffsetDateTime, TimeUtil.zeroOffsetDateTime, 10_000L
        );
        storedAddr.setDirty(false);
        PCBRangeEntity storedRange = new PCBRangeEntity(
                1L, "192.0.2.0/24", "torrent-1", 0.5, 500L, 500L, 0, 0,
                OffsetDateTime.now(), OffsetDateTime.now(), "dl-1",
                TimeUtil.zeroOffsetDateTime, TimeUtil.zeroOffsetDateTime, 10_000L
        );
        storedRange.setDirty(false);

        when(pcbAddressDao.fetchFromDatabase("torrent-1", ip, 6881, "dl-1")).thenReturn(storedAddr);
        when(pcbRangeDao.fetchFromDatabase("torrent-1", "192.0.2.0/24", "dl-1")).thenReturn(storedRange);

        Peer reconnectedIdle = mockPeer("192.0.2.20", 6881, 0L, 0L, 0.5);
        assertEquals(PeerAction.NO_ACTION, pcb.shouldBanPeer(torrent, reconnectedIdle, downloader, task).action());
        assertEquals(0L, storedAddr.getLastReportUploaded());
        assertEquals(0L, storedRange.getLastReportUploaded());

        Peer secondSession = mockPeer("192.0.2.20", 6881, 600L, 100L, 0.5);
        assertEquals(PeerAction.NO_ACTION, pcb.shouldBanPeer(torrent, secondSession, downloader, task).action());

        assertEquals(1100L, storedAddr.getTrackingUploadedIncreaseTotal());
        assertEquals(1100L, storedRange.getTrackingUploadedIncreaseTotal());
    }

    @Test
    void nonUploadingUntrackedPeerDoesNotCreateNewEntriesOrWriteDatabase() {
        Downloader downloader = mockDownloader();
        Torrent torrent = mockTorrent();
        PipelineTask<?> task = mock(PipelineTask.class);

        Peer untrackedIdle = mockPeer("192.0.2.30", 6881, 0L, 0L, 1.0);
        assertEquals(PeerAction.NO_ACTION, pcb.shouldBanPeer(torrent, untrackedIdle, downloader, task).action());

        assertEquals(0, addrCache.size());
        assertEquals(0, prefixCache.size());
        verify(pcbAddressDao, never()).upsert(any());
        verify(pcbRangeDao, never()).upsert(any());
    }

    @Test
    void nonUploadingReconnectUpdatesProgressForTrackedPeerAndDetectsRewind() throws Exception {
        setField(pcb, "maximumDifference", 0.1);
        setField(pcb, "rewindMaximumDifference", 0.07);
        setField(pcb, "fastPcbTestPercentage", 0.0);
        setField(pcb, "blockAbnormalColdStart", false);

        Downloader downloader = mockDownloader();
        Torrent torrent = mock(Torrent.class);
        long size = 100L * 1024 * 1024;
        when(torrent.getId()).thenReturn("torrent-rewind");
        when(torrent.getSize()).thenReturn(size);
        when(torrent.getCompletedSize()).thenReturn(size);
        PipelineTask<?> task = mock(PipelineTask.class);

        Peer firstSession = mockPeer("192.0.2.40", 6881, 80L * 1024 * 1024, 100L, 0.9);
        assertEquals(PeerAction.NO_ACTION, pcb.shouldBanPeer(torrent, firstSession, downloader, task).action());

        Peer reconnectedIdle = mockPeer("192.0.2.40", 6881, 0L, 0L, 1.0);
        assertEquals(PeerAction.NO_ACTION, pcb.shouldBanPeer(torrent, reconnectedIdle, downloader, task).action());

        Peer secondSession = mockPeer("192.0.2.40", 6881, 10L * 1024 * 1024, 100L, 0.85);
        assertEquals(PeerAction.BAN, pcb.shouldBanPeer(torrent, secondSession, downloader, task).action());
    }

    @Test
    void sameAddressTracksMissesAndUploadsSeparatelyByPort() throws Exception {
        Downloader downloader = mockDownloader();
        Torrent torrent = mockTorrent();
        PipelineTask<?> task = mock(PipelineTask.class);
        String ip = "192.0.2.51";
        for (int port : new int[]{6881, 6882}) {
            pcb.shouldBanPeer(torrent, mockPeer(ip, port, 0L, 0L, 0.5), downloader, task);
            verify(pcbAddressDao).fetchFromDatabase("torrent-1", InetAddress.getByName(ip), port, "dl-1");
        }
        for (int port : new int[]{6881, 6882}) {
            pcb.shouldBanPeer(torrent, mockPeer(ip, port, 500L, 100L, 0.5), downloader, task);
        }
        assertEquals(2, addrCache.size());
        assertEquals(1, prefixCache.size());
    }

    @Test
    void nonUploadingUntrackedPeerUsesNegativeCacheAndInvalidatesOnUpload() throws Exception {
        Downloader downloader = mockDownloader();
        Torrent torrent = mockTorrent();
        PipelineTask<?> task = mock(PipelineTask.class);
        InetAddress ip = InetAddress.getByName("192.0.2.50");

        Peer untrackedIdle = mockPeer("192.0.2.50", 6881, 0L, 0L, 0.5);
        assertEquals(PeerAction.NO_ACTION, pcb.shouldBanPeer(torrent, untrackedIdle, downloader, task).action());
        assertEquals(PeerAction.NO_ACTION, pcb.shouldBanPeer(torrent, untrackedIdle, downloader, task).action());

        verify(pcbAddressDao, times(1)).fetchFromDatabase("torrent-1", ip, 6881, "dl-1");
        verify(pcbRangeDao, times(1)).fetchFromDatabase("torrent-1", "192.0.2.0/24", "dl-1");

        Peer uploadingSession = mockPeer("192.0.2.50", 6881, 500L, 100L, 0.5);
        assertEquals(PeerAction.NO_ACTION, pcb.shouldBanPeer(torrent, uploadingSession, downloader, task).action());

        verify(pcbAddressDao, times(2)).fetchFromDatabase("torrent-1", ip, 6881, "dl-1");
        verify(pcbRangeDao, times(2)).fetchFromDatabase("torrent-1", "192.0.2.0/24", "dl-1");
    }
}
