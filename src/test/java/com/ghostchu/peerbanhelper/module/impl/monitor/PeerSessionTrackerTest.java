package com.ghostchu.peerbanhelper.module.impl.monitor;

import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.peer.PeerFlag;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerRecordServiceImpl;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionMetricsTrackEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import inet.ipaddr.IPAddressString;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class PeerSessionTrackerTest {

    private static PeerAddress peerAddress(String ip, int port) throws Exception {
        PeerAddress addr = new PeerAddress(ip, port, ip);
        Field f = PeerAddress.class.getDeclaredField("address");
        f.setAccessible(true);
        f.set(addr, new IPAddressString(ip).getAddress().toPrefixBlock());
        return addr;
    }

    private static Downloader stubDownloader(String id) {
        return (Downloader) Proxy.newProxyInstance(
                Downloader.class.getClassLoader(),
                new Class<?>[]{Downloader.class},
                (_, method, _) -> "getId".equals(method.getName()) ? id : null
        );
    }

    private static Torrent stubTorrent(String hash, String name, long size, boolean isPrivate, double progress) {
        return (Torrent) Proxy.newProxyInstance(
                Torrent.class.getClassLoader(),
                new Class<?>[]{Torrent.class},
                (_, method, _) -> switch (method.getName()) {
                    case "getId" -> hash;
                    case "getHash" -> hash;
                    case "getName" -> name;
                    case "getSize" -> size;
                    case "getCompletedSize", "getRtDownloadSpeed", "getRtUploadSpeed" -> 0L;
                    case "isPrivate" -> isPrivate;
                    case "getProgress" -> progress;
                    default -> null;
                }
        );
    }

    private static Peer stubPeer(
            PeerAddress addr,
            String peerId,
            String clientName,
            long uploaded,
            long downloaded,
            long uploadSpeed,
            long downloadSpeed,
            double progress,
            String flagsStr,
            boolean handshaking
    ) {
        PeerFlag flags = flagsStr == null ? null : new PeerFlag(flagsStr);
        return (Peer) Proxy.newProxyInstance(
                Peer.class.getClassLoader(),
                new Class<?>[]{Peer.class},
                (_, method, _) -> switch (method.getName()) {
                    case "getPeerAddress" -> addr;
                    case "getPeerId" -> peerId;
                    case "getClientName" -> clientName;
                    case "getUploaded" -> uploaded;
                    case "getDownloaded" -> downloaded;
                    case "getUploadSpeed" -> uploadSpeed;
                    case "getDownloadSpeed" -> downloadSpeed;
                    case "getProgress" -> progress;
                    case "getFlags" -> flags;
                    case "getExtensions" -> List.of("ut_pex");
                    case "isHandshaking" -> handshaking;
                    default -> null;
                }
        );
    }

    @Test
    void allDisabledFastPathDoesNotCacheAnything() throws Exception {
        PeerSessionTracker tracker = new PeerSessionTracker();
        PeerAddress addr = peerAddress("1.2.3.4", 12345);
        tracker.onPeersRetrieved(
                stubDownloader("dl1"),
                stubTorrent("hash1", "t1", 1000L, false, 0.5),
                List.of(stubPeer(addr, "-qB4600-", "qBittorrent", 100, 200, 10, 20, 0.5, "D", false)),
                mock(PipelineTask.class)
        );
        assertNull(tracker.getSession("dl1", "hash1", addr.getAddress().toCompressedString(), 12345));
        List<PeerRecordServiceImpl.PeerRecordCachingEntire> records = new ArrayList<>();
        List<PeerConnectionMetricsTrackEntity> metrics = new ArrayList<>();
        tracker.flushDirtyPeerRecords(records::addAll);
        tracker.flushDailySessionFlags(metrics::addAll);
        assertEquals(0, records.size());
        assertEquals(0, metrics.size());
    }

    @Test
    void singlePassUpdatesRecordingAndDailyFlagsAndSessionLookup() throws Exception {
        PeerSessionTracker tracker = new PeerSessionTracker();
        tracker.setPeerRecordingEnabled(true);
        tracker.setSessionAnalyseEnabled(true);

        Downloader dl = stubDownloader("dl1");
        Torrent torrent = stubTorrent("hash1", "t1", 1000L, false, 0.5);
        PeerAddress addr = peerAddress("1.2.3.4", 12345);
        String ipStr = addr.getAddress().toCompressedString();

        tracker.onPeersRetrieved(
                dl, torrent,
                List.of(stubPeer(addr, "-qB4600-", "qBittorrent", 100, 200, 50, 80, 0.5, "D", false)),
                mock(PipelineTask.class)
        );
        tracker.onPeersRetrieved(
                dl, torrent,
                List.of(stubPeer(addr, "-qB4600-", "qBittorrent", 150, 260, 40, 120, 0.6, "DU", false)),
                mock(PipelineTask.class)
        );

        PeerSessionTracker.TrackedPeerSession live = tracker.getSession("dl1", "hash1", ipStr, 12345);
        assertNotNull(live);
        assertNotNull(live.getFirstTimeSeen());
        assertEquals(150L, live.getLatestPeerWrapper().getUploaded());
        assertEquals(260L, live.getLatestPeerWrapper().getDownloaded());

        List<PeerRecordServiceImpl.PeerRecordCachingEntire> records = new ArrayList<>();
        tracker.flushDirtyPeerRecords(records::addAll);
        assertEquals(1, records.size());
        assertEquals("dl1", records.get(0).getDownloader());

        List<PeerConnectionMetricsTrackEntity> metrics = new ArrayList<>();
        tracker.flushDailySessionFlags(metrics::addAll);
        assertEquals(1, metrics.size());
        assertEquals(new PeerFlag("DU").getLtStdString(), metrics.get(0).getLastFlags());
    }

    @Test
    void flushDirtyPeerRecordsFoldsMultiplePortsOfSameIpAndTorrent() throws Exception {
        PeerSessionTracker tracker = new PeerSessionTracker();
        tracker.setPeerRecordingEnabled(true);

        Downloader dl = stubDownloader("dl1");
        Torrent torrent = stubTorrent("hash1", "t1", 1000L, false, 0.5);
        PeerAddress addr1 = peerAddress("1.2.3.4", 12345);
        PeerAddress addr2 = peerAddress("1.2.3.4", 54321);

        tracker.onPeersRetrieved(
                dl, torrent,
                List.of(stubPeer(addr1, "-qB4600-", "qBittorrent", 100, 200, 10, 20, 0.5, "D", false)),
                mock(PipelineTask.class)
        );
        Thread.sleep(5);
        tracker.onPeersRetrieved(
                dl, torrent,
                List.of(stubPeer(addr2, "-qB4600-", "qBittorrent", 300, 400, 10, 20, 0.5, "U", false)),
                mock(PipelineTask.class)
        );

        List<PeerRecordServiceImpl.PeerRecordCachingEntire> records = new ArrayList<>();
        tracker.flushDirtyPeerRecords(records::addAll);
        assertEquals(1, records.size());
        assertEquals(54321, records.get(0).getPeer().toPeerAddress().getPort());
    }

    @Test
    void dirtyFlagsAndDailyEntriesRollbackOnWriterFailure() throws Exception {
        PeerSessionTracker tracker = new PeerSessionTracker();
        tracker.setPeerRecordingEnabled(true);
        tracker.setSessionAnalyseEnabled(true);

        PeerAddress addr = peerAddress("1.2.3.4", 12345);
        tracker.onPeersRetrieved(
                stubDownloader("dl1"),
                stubTorrent("hash1", "t1", 1000L, false, 0.5),
                List.of(stubPeer(addr, "-qB4600-", "qBittorrent", 100, 200, 10, 20, 0.5, "D", false)),
                mock(PipelineTask.class)
        );

        assertThrows(RuntimeException.class, () -> tracker.flushDirtyPeerRecords(_ -> {
            throw new RuntimeException("record boom");
        }));
        assertThrows(RuntimeException.class, () -> tracker.flushDailySessionFlags(_ -> {
            throw new RuntimeException("metrics boom");
        }));

        List<PeerRecordServiceImpl.PeerRecordCachingEntire> records = new ArrayList<>();
        List<PeerConnectionMetricsTrackEntity> metrics = new ArrayList<>();
        tracker.flushDirtyPeerRecords(records::addAll);
        tracker.flushDailySessionFlags(metrics::addAll);

        assertEquals(1, records.size());
        assertEquals(1, metrics.size());
    }
}
