package com.ghostchu.peerbanhelper.module.impl.monitor;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.ghostchu.peerbanhelper.banpipeline.PipelineTask;
import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.peer.PeerFlag;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.driver.common.InetTypeHandlerForwarder;
import com.ghostchu.peerbanhelper.databasent.driver.common.OffsetDateTimeTypeHandlerForwarder;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerConnectionMetricsMapper;
import com.ghostchu.peerbanhelper.databasent.service.PeerConnectionMetricsService;
import com.ghostchu.peerbanhelper.databasent.service.impl.common.PeerConnectionMetricsServiceImpl;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionMetricsEntity;
import com.ghostchu.peerbanhelper.databasent.table.PeerConnectionMetricsTrackEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import inet.ipaddr.IPAddressString;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionAnalyseServiceModuleTest {
    @BeforeAll
    static void initTableInfo() {
        var config = new MybatisConfiguration();
        config.getTypeHandlerRegistry().register(new InetTypeHandlerForwarder());
        config.getTypeHandlerRegistry().register(new OffsetDateTimeTypeHandlerForwarder());
        var assistant = new MapperBuilderAssistant(config, "");
        TableInfoHelper.initTableInfo(assistant, PeerConnectionMetricsTrackEntity.class);
        TableInfoHelper.initTableInfo(assistant, PeerConnectionMetricsEntity.class);
    }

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

    private static Torrent stubTorrent(String hash) {
        return (Torrent) Proxy.newProxyInstance(
                Torrent.class.getClassLoader(),
                new Class<?>[]{Torrent.class},
                (_, method, _) -> switch (method.getName()) {
                    case "getId" -> hash;
                    case "getHash" -> hash;
                    case "getName" -> "test-torrent";
                    case "getSize" -> 1024L;
                    case "getCompletedSize", "getRtDownloadSpeed", "getRtUploadSpeed" -> 0L;
                    case "isPrivate" -> false;
                    case "getProgress" -> 0.5;
                    default -> null;
                }
        );
    }

    private static Peer stubPeer(PeerAddress addr, String flagsStr) {
        PeerFlag flags = new PeerFlag(flagsStr);
        return (Peer) Proxy.newProxyInstance(
                Peer.class.getClassLoader(),
                new Class<?>[]{Peer.class},
                (_, method, _) -> switch (method.getName()) {
                    case "getPeerAddress" -> addr;
                    case "getPeerId" -> "-qB4600-";
                    case "getClientName" -> "qBittorrent";
                    case "getProgress" -> 0.5;
                    case "getUploaded", "getDownloaded", "getUploadSpeed", "getDownloadSpeed" -> 0L;
                    case "getFlags" -> flags;
                    case "getExtensions" -> List.of();
                    case "isHandshaking" -> false;
                    default -> null;
                }
        );
    }

    @Test
    void flushDataSkipsTransactionWhenNoSessionsTracked() {
        PeerSessionTracker tracker = new PeerSessionTracker();
        tracker.setSessionAnalyseEnabled(true);
        PeerConnectionMetricsService metricsService = mock(PeerConnectionMetricsService.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);

        SessionAnalyseServiceModule module = new SessionAnalyseServiceModule(tracker, metricsService, tx);
        module.flushData();

        verify(tx, never()).executeWithoutResult(any());
        verify(metricsService, never()).aggregating(any());
        verify(metricsService, never()).saveAggregating(any(), eq(false));
    }

    @Test
    @SuppressWarnings("unchecked")
    void flushDataAggregatesInMemorySessionsAndRestoresOnFailure() throws Exception {
        PeerSessionTracker tracker = new PeerSessionTracker();
        tracker.setSessionAnalyseEnabled(true);
        PeerConnectionMetricsService metricsService = mock(PeerConnectionMetricsService.class);
        TransactionTemplate tx = mock(TransactionTemplate.class);

        doAnswer(inv -> {
            Consumer<TransactionStatus> action = inv.getArgument(0);
            action.accept(mock(TransactionStatus.class));
            return null;
        }).when(tx).executeWithoutResult(any());

        when(metricsService.aggregating(any())).thenReturn(List.of(new PeerConnectionMetricsEntity()));

        tracker.onPeersRetrieved(
                stubDownloader("qb-test"),
                stubTorrent("hash1"),
                List.of(stubPeer(peerAddress("1.2.3.4", 12345), "D")),
                mock(PipelineTask.class)
        );

        SessionAnalyseServiceModule module = new SessionAnalyseServiceModule(tracker, metricsService, tx);

        // Simulate failure during saveAggregating -> entries should be restored to tracker.
        doThrow(new IllegalStateException("db failure"))
                .when(metricsService).saveAggregating(any(), eq(false));
        assertThrows(IllegalStateException.class, module::flushData);

        // Next flush should retry and succeed with the restored entry.
        doAnswer(_ -> null).when(metricsService).saveAggregating(any(), eq(false));
        module.flushData();

        verify(tx, times(2)).executeWithoutResult(any());
        ArgumentCaptor<List<PeerConnectionMetricsTrackEntity>> captor = ArgumentCaptor.forClass(List.class);
        verify(metricsService, times(2)).aggregating(captor.capture());
        assertEquals(1, captor.getAllValues().get(0).size());
        assertEquals(1, captor.getAllValues().get(1).size());
        assertEquals("qb-test", captor.getAllValues().get(1).get(0).getDownloader());
        assertEquals("D", captor.getAllValues().get(1).get(0).getLastFlags());

        // Subsequent flush should be empty.
        module.flushData();
        verify(tx, times(2)).executeWithoutResult(any());
    }

    @Test
    void entityMergeIncludesLocalNotInterestedAndAllCounters() {
        PeerConnectionMetricsEntity base = new PeerConnectionMetricsEntity()
                .setTotalConnections(1)
                .setIncomingConnections(2)
                .setRemoteRefuseTransferToClient(3)
                .setRemoteAcceptTransferToClient(4)
                .setLocalRefuseTransferToPeer(5)
                .setLocalAcceptTransferToPeer(6)
                .setLocalNotInterested(7)
                .setQuestionStatus(8)
                .setOptimisticUnchoke(9)
                .setFromDHT(10)
                .setFromPEX(11)
                .setFromLSD(12)
                .setFromTrackerOrOther(13)
                .setRc4Encrypted(14)
                .setPlainTextEncrypted(15)
                .setUtpSocket(16)
                .setTcpSocket(17);

        PeerConnectionMetricsEntity appender = new PeerConnectionMetricsEntity()
                .setTotalConnections(10)
                .setIncomingConnections(20)
                .setRemoteRefuseTransferToClient(30)
                .setRemoteAcceptTransferToClient(40)
                .setLocalRefuseTransferToPeer(50)
                .setLocalAcceptTransferToPeer(60)
                .setLocalNotInterested(70)
                .setQuestionStatus(80)
                .setOptimisticUnchoke(90)
                .setFromDHT(100)
                .setFromPEX(110)
                .setFromLSD(120)
                .setFromTrackerOrOther(130)
                .setRc4Encrypted(140)
                .setPlainTextEncrypted(150)
                .setUtpSocket(160)
                .setTcpSocket(170);

        base.merge(appender);

        assertEquals(11, base.getTotalConnections());
        assertEquals(22, base.getIncomingConnections());
        assertEquals(33, base.getRemoteRefuseTransferToClient());
        assertEquals(44, base.getRemoteAcceptTransferToClient());
        assertEquals(55, base.getLocalRefuseTransferToPeer());
        assertEquals(66, base.getLocalAcceptTransferToPeer());
        assertEquals(77, base.getLocalNotInterested());
        assertEquals(88, base.getQuestionStatus());
        assertEquals(99, base.getOptimisticUnchoke());
        assertEquals(110, base.getFromDHT());
        assertEquals(121, base.getFromPEX());
        assertEquals(132, base.getFromLSD());
        assertEquals(143, base.getFromTrackerOrOther());
        assertEquals(154, base.getRc4Encrypted());
        assertEquals(165, base.getPlainTextEncrypted());
        assertEquals(176, base.getUtpSocket());
        assertEquals(187, base.getTcpSocket());
    }

    @Test
    void saveAggregatingWritesOverwritingEntityAndMergesWhenNotOverwriting() {
        PeerConnectionMetricsMapper mapper = mock(PeerConnectionMetricsMapper.class);
        PeerConnectionMetricsServiceImpl service = new PeerConnectionMetricsServiceImpl(mock(TransactionTemplate.class)) {
            {
                this.baseMapper = mapper;
            }
        };

        OffsetDateTime ts = OffsetDateTime.parse("2026-12-31T00:00:00Z");

        // overwrite = true
        PeerConnectionMetricsEntity existingOverwrite = new PeerConnectionMetricsEntity()
                .setId(42L)
                .setTimeframeAt(ts)
                .setDownloader("qb-test")
                .setTotalConnections(100)
                .setLocalNotInterested(5);
        PeerConnectionMetricsEntity incomingOverwrite = new PeerConnectionMetricsEntity()
                .setTimeframeAt(ts)
                .setDownloader("qb-test")
                .setTotalConnections(7)
                .setLocalNotInterested(2);
        when(mapper.selectOne(any())).thenReturn(existingOverwrite);

        service.saveAggregating(List.of(incomingOverwrite), true);

        ArgumentCaptor<PeerConnectionMetricsEntity> captor = ArgumentCaptor.forClass(PeerConnectionMetricsEntity.class);
        verify(mapper).insertOrUpdate(captor.capture());
        PeerConnectionMetricsEntity overwritten = captor.getValue();
        assertEquals(42L, overwritten.getId());
        assertEquals(7, overwritten.getTotalConnections());
        assertEquals(2, overwritten.getLocalNotInterested());

        // overwrite = false
        PeerConnectionMetricsEntity existingMerge = new PeerConnectionMetricsEntity()
                .setId(99L)
                .setTimeframeAt(ts)
                .setDownloader("qb-test")
                .setTotalConnections(10)
                .setLocalNotInterested(3);
        PeerConnectionMetricsEntity incomingMerge = new PeerConnectionMetricsEntity()
                .setTimeframeAt(ts)
                .setDownloader("qb-test")
                .setTotalConnections(5)
                .setLocalNotInterested(4);
        when(mapper.selectOne(any())).thenReturn(existingMerge);

        service.saveAggregating(List.of(incomingMerge), false);

        verify(mapper, times(2)).insertOrUpdate(captor.capture());
        PeerConnectionMetricsEntity merged = captor.getValue();
        assertEquals(99L, merged.getId());
        assertEquals(15, merged.getTotalConnections());
        assertEquals(7, merged.getLocalNotInterested());
    }
}
