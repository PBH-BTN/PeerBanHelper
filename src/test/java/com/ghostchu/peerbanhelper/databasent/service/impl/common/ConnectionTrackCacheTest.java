package com.ghostchu.peerbanhelper.databasent.service.impl.common;

import com.ghostchu.peerbanhelper.bittorrent.peer.Peer;
import com.ghostchu.peerbanhelper.bittorrent.torrent.Torrent;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerConnectionExtensionsTrackMapper;
import com.ghostchu.peerbanhelper.databasent.mapper.java.PeerConnectionMetricsTrackMapper;
import com.ghostchu.peerbanhelper.databasent.service.TorrentService;
import com.ghostchu.peerbanhelper.databasent.table.TorrentEntity;
import com.ghostchu.peerbanhelper.downloader.Downloader;
import com.ghostchu.peerbanhelper.util.TimeUtil;
import com.ghostchu.peerbanhelper.wrapper.PeerAddress;
import inet.ipaddr.IPAddressString;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class ConnectionTrackCacheTest {
    @Test
    void deduplicatesPerDayRetriesRollbackAndNeverReplaysConsumedSamples() throws Exception {
        var tx = new TransactionTemplate(mock(PlatformTransactionManager.class));
        var metricsMapper = mock(PeerConnectionMetricsTrackMapper.class);
        var extensionsMapper = mock(PeerConnectionExtensionsTrackMapper.class);
        var metrics = new PeerConnectionMetricsTrackServiceImpl(tx) {{
            this.baseMapper = metricsMapper;
        }};
        var extensions = new PeerConnectionExtensionsTrackServiceImpl(tx) {{
            this.baseMapper = extensionsMapper;
        }};
        var torrents = mock(TorrentService.class);
        when(torrents.createIfNotExists(any())).thenReturn(new TorrentEntity().setId(7L));
        for (var service : List.of(metrics, extensions)) {
            var field = service.getClass().getSuperclass().getDeclaredField("torrentService");
            field.setAccessible(true);
            field.set(service, torrents);
        }
        var dl = mock(Downloader.class);
        when(dl.getId()).thenReturn("dl");
        var torrent = mock(Torrent.class);
        var peer = mock(Peer.class);
        var ip = new IPAddressString("192.0.2.1").getAddress();
        when(peer.getPeerAddress()).thenReturn(new PeerAddress("192.0.2.1", 6881, null, 0, null, 0,
                "192.0.2.1", ip, 6881, false, false));
        when(peer.getExtensions()).thenReturn(List.of("a", "b", "a"));
        var day = OffsetDateTime.parse("2026-12-31T00:00Z");
        try (var time = mockStatic(TimeUtil.class)) {
            for (var date : List.of(day, day, day.plusDays(1))) {
                time.when(() -> TimeUtil.getStartOfToday(anyLong())).thenReturn(date);
                metrics.syncPeers(dl, torrent, List.of(peer));
                extensions.syncPeers(dl, torrent, List.of(peer));
            }
        }
        doThrow(new IllegalStateException("rollback")).doNothing().when(metricsMapper).upsert(any());
        assertThrows(IllegalStateException.class, metrics::flushAll);
        metrics.withFlushLock(metrics::flushAll);
        extensions.withFlushLock(extensions::flushAll);
        metrics.closeCache();
        extensions.closeCache();
        verify(metricsMapper, times(3)).upsert(any());
        verify(extensionsMapper, times(2)).upsert(argThat(row -> row.getTimeframeAt().equals(day)));
        verify(extensionsMapper, times(2)).upsert(argThat(row -> row.getTimeframeAt().equals(day.plusDays(1))));
        verifyNoMoreInteractions(metricsMapper, extensionsMapper);
    }
}
